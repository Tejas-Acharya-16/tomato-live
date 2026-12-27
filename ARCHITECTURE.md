# Architecture

```mermaid
%%{init: {"flowchart": {"nodeSpacing": 30, "rankSpacing": 50}}}%%
flowchart TB
  U["Customer, restaurant, rider"] -->|HTTPS| LB
  P[Payment provider] -->|signed webhook| LB
  LB[Load balancer] --> servers

  subgraph servers [Two equal servers, each doing all of this]
    direction LR
    W[Dispatch workers] ~~~ A[API] ~~~ T[Live tracking, ETA] ~~~ S[AI support]
  end

  servers -->|"orders, jobs, offers<br>row locks, SKIP LOCKED"| PG[(PostgreSQL)]
  servers <-->|"rider positions, who is near<br>one Lua script, pub/sub"| RD[(Redis)]
  servers <-->|"finds the words only<br>3 read-only tools"| G[Gemini]
```

## Data model

| Table | Holds | Key guarantee |
|---|---|---|
| `orders` | state, payment flag, rider | unique `(customer_id, idempotency_key)` |
| `riders` | capacity, active_orders | `CHECK active_orders <= capacity` |
| `offers` | who was asked, expiry | one pending and one accepted offer per order |
| `dispatch_jobs` | orders that need a rider | one job per order |
| `freed_slots` | riders who just finished an order | written by the request, used up by a worker |
| `payment_events` | processed webhook ids | primary key stops replays |
| `refunds` | money that has to go back, when to try, provider reference | primary key: one refund per order |
| `order_events` | timeline | feeds support answers and delay reasons |

Redis: `riders:geo` (positions) and `riders:seen` (last ping), always written together by one Lua script.

## Who may move an order

PLACED → ACCEPTED → READY → PICKED_UP → DELIVERED, or CANCELLED before pickup. Anything else is a 409.

| Step | Who | Extra condition |
|---|---|---|
| ACCEPTED, READY | the order's restaurant | paid before ACCEPTED |
| PICKED_UP, DELIVERED | the assigned rider | |
| CANCELLED | the customer while PLACED, the restaurant until pickup, the server after 10 minutes without a rider | |

An admin may do any step the state machine allows. Moving somebody else's order is a 403. Reading it is a 404.

## No double assignment, no over-capacity

1. Lock order everywhere: order, then offer, then rider.
2. Accept holds the order lock, checks the offer is pending and unexpired by the database clock,
   then runs `UPDATE riders ... WHERE active_orders < capacity`.
3. The dispatcher locks the rider and counts load plus open offers before offering.
4. Unique indexes and the CHECK constraint back this up if the code is ever wrong.

Each layer was removed to see whether the other holds ([docs/proof.md](docs/proof.md)). Without any lock, PostgreSQL refused
about 30 writes per rush and no order went wrong. Without the database rules, the locks alone kept it at zero. Without
both, 9 to 11 of 300 orders went to two riders.

From "food is ready" to an accepted offer, on time and too late:

```mermaid
%%{init: {"sequence": {"actorMargin": 30, "width": 120, "messageMargin": 30, "mirrorActors": false}}}%%
sequenceDiagram
  participant D as Rider
  participant A as API
  participant P as PostgreSQL
  participant W as Worker
  Note over A: restaurant says READY
  A->>P: new status + job,<br/>one transaction
  A-->>W: wake up, after the commit
  rect rgba(128, 128, 160, 0.18)
    Note over P,W: one transaction
    W->>P: claim the job (SKIP LOCKED),<br/>lock the order
    W->>W: who is near? (Redis)
    W->>P: lock the nearest free rider,<br/>write the offer
  end
  alt accept within 30 s
    D->>A: accept
    A->>P: lock order, check offer,<br/>take a place if one is free
    A-->>D: 200
  else accept too late
    W->>P: offer EXPIRED,<br/>ask the next rider
    D->>A: accept
    A->>P: lock order, check offer
    A-->>D: 409 OFFER_EXPIRED
  end
```

## Refunds

A row in `refunds` is written in the transaction that cancels a paid order. The same happens when money arrives
for an order that is already cancelled: both take the order's lock, so whichever comes second sees the other.

A worker with a thread of its own claims the row, commits, and only then calls the provider. No lock is held
while we wait for somebody else's server. If the call fails, or our server dies before the answer is stored, the
refund is due again after a minute, then 2, 4 and so on. Every try carries the order id as the idempotency key,
so asking twice moves the money once.

## The arrival time

Straight-line distance x 1.3 at 20 km/h, along the rider's real stops: from where they are to the nearest next
stop, again and again, until this order's door. So the second customer on a shared trip is told about the first
stop, and the moment that one is delivered their time falls.

Before a rider is assigned it is cooking time plus 5 minutes to find one. Cooking time is the median of the
kitchen's last 20 orders, or 10 minutes while there are fewer than 5. A stage that is already late is not
treated as nearly done: food that has taken 40 minutes is expected to need another 10.

A ping needs no SQL for this. Tracking keeps the list of stops and renews it when one of the rider's orders changes.

## More orders than riders

An order with no free rider stays in `dispatch_jobs` and is retried with a wider radius, every 2 s
rising to 5 s, and cancelled after 10 minutes. The queue is served oldest first.

Dispatch never runs inside a request. The request that finishes an order only writes a `freed_slots`
row. A worker then gives the rider the space back and offers them the longest-waiting order within
reach, both in one transaction, so no other worker can hand that space to a newer order first.

From 5 waiting orders ("surge") drops may be 3 km apart and still be batched,
instead of 1.5 km. `GET /api/ops/surge` shows demand against online riders.

## Two servers

Caddy ends HTTPS and shares the requests between two equal servers (`deploy/caddy/Caddyfile`). No server keeps
anything that another one needs: orders, jobs and offers are in PostgreSQL, positions, limits and messages in Redis.

- **A server dies:** the first request that cannot reach it goes to the other one, also when the first had already
  read it. That is safe because every POST may arrive twice: orders have an `Idempotency-Key`, payments an event id,
  and accepts and status changes are checked under the order's lock. Docker starts the dead server again.
- **A deploy** replaces one server, waits until it answers, then replaces the other. For a moment old code runs on
  new tables, so a migration may add things but not rename or remove what is still in use.
- **Tracking streams** of a server that stops are cut. A browser reconnects by itself, reaches the other server and
  gets the current state first.

PostgreSQL, Redis and the machine itself are still single. The next step is a managed database with a standby.

## Limits on untrusted input

Bodies over 64 KB get 413. Money is range-checked before arithmetic. Rate limits apply to sign-in,
test-actor creation, support questions and order creation, and fail open if Redis is down.
The minute slides (`RateLimiter`): this minute's count plus the part of the last one that still overlaps.
An LLM answer is thrown away if it names a stage the order has not reached, or quotes a number of
minutes that no tool returned.

## When something fails

Tested with [1,304 random failures](docs/proof.md#what-survives-hours-of-random-failures): all 90,480 orders were delivered.

| Failure | What happens |
|---|---|
| A server is killed | Its open transactions roll back, so its jobs are still queued and the other server takes them. Requests go to the other server at once |
| Dispatch gets slow or stuck | `GET /api/ops/now`: `queue_behind_seconds` grows. Above a few seconds, wake somebody up |
| Redis is down | Orders, payments and status changes still work, without rider positions. Pings and dispatch answer 503 or wait, and recover by themselves |
| Postgres is down | 503 after 5 s, not a hanging request |
| One order always fails to dispatch | It is moved back 10 s each time, so it cannot block the orders behind it |
| The payment provider is down | Refunds stay `PENDING` and are tried again, at first after a minute, at most an hour apart |
| The AI is slow or down | A busy reply is retried once. After 12 s in total the customer gets a template answer with the same facts |
| A rider's phone loses the network | After 20 s without a ping they are asked after all others, because an offer nobody reads costs the food 30 s. After 60 s they are offline |
| A rider accepts but never comes | `GET /api/ops/delays` shows it. `POST /api/ops/orders/:id/reassign` finds another rider. A person decides, because a silent rider may be two minutes away |
| A message between servers is lost | Every 5 s each server compares its watched orders with the database, in one query, and sends what it missed |
| Redis or PostgreSQL comes back with a new address | Every server looks the address up again: connected within 2.3 s in [513 tries](docs/proof.md#does-a-server-find-a-database-that-has-moved) |
| Redis is down when a server starts | The server starts, and subscribes as soon as Redis answers |
| More customers want to watch than the memory allows | From 2,000 viewers on, a server answers the next one with 503, and that customer asks `GET /api/orders/:id` every few seconds instead. Orders, payments and dispatch do not notice |
| A tracking client reads slowly | Pushes run on one virtual thread each and lock only their own order, so other orders are not delayed |

## Known gaps

- The check on AI answers reads English and Hindi, in both scripts. An answer in another language passes
  unchecked, so clients should show the `status` field next to it, which always comes from the database.
- Refunds go to a mock provider, like the payments of the brief. `PaymentProvider` is the one class to replace.
- If a server dies after saving a status change but before answering, the client's repeated request gets a 409, because the
  order has already moved. The client should then read the order. An accept or an order creation can simply be repeated.
- The limit of viewers is per server, not per person. Somebody with one account could take many places.
- The webhook accepts signatures up to 300 s old; repeats inside that window are stopped by the event id.

## Trade-offs

| Chosen | Instead of | Why, and the cost |
|---|---|---|
| Queue in Postgres | Redis Streams, Kafka | Enqueue commits with the status change, so no lost jobs. The commit wakes a worker on the same server at once; another server's workers look every 300 ms |
| Plain SQL | JPA | Every lock is visible |
| Positions only in Redis | Postgres rows | Cheap writes. A Redis restart loses positions until the next ping |
| Small JWT filter | Spring Security | Less to configure. No ready-made extras such as refresh tokens |
| Redis pub/sub between servers | Redis Streams, sticky sessions | Nothing to clean up, and a lost message only costs 5 s, because it carries an id and never the state |
| SSE | WebSocket | Traffic is one way. Browsers reconnect on their own |
| Jackson 2's defaults on Spring Boot 4 | Jackson 3's own defaults | Fields keep their order, so the hash that recognises a repeated order is the same before and after the upgrade |
| Client-sent item prices | Menu service | Menus are out of scope. Not safe for production |
| Rule-based delay reasons | LLM | Same data, same answer |

## Scaling

- Location writes: one Redis round trip per ping, no SQL. 10,000 riders at one ping per 5 s is
  2,000 pings per second; the live server took 3,858 (see Measured in the README). Next step: shard the GEO set by city.
- A ping looks up the orders its rider carries. It does not scan the open tracking streams.
- Tracking: a customer may be connected to any server. The script that stores a ping also publishes it,
  in the same round trip, and every server passes it on to its own streams. Next step: one channel per city,
  because now each server hears every ping.
- Every open stream costs about 115 KB in the server and 180 KB in the load balancer. With 4,000 customers watching, all
  containers together needed 2.7 GB ([docs/proof.md](docs/proof.md)). With `MAX_VIEWERS=4000` and more memory the same two servers held 8,000.
- Old orders cost nothing: one million of them in the database changed neither the waiting time nor any list.
- Dispatch workers can run on many servers, because jobs are claimed with `SKIP LOCKED`.
  The live link runs two. GitHub runs the contract check on every push with two servers, calls to one and tracking
  to the other, and then kills one of them under load.
