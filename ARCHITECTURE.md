# Architecture

```mermaid
flowchart LR
  C[Customer] -->|orders, support| API
  R[Restaurant] -->|status| API
  D[Rider] -->|ping every 5 s, accept| API
  P[Payment provider] -->|signed webhook| API
  API -->|order + job, one transaction| PG[(PostgreSQL)]
  API -->|GEOADD| RD[(Redis)]
  W[Dispatch workers] -->|SKIP LOCKED jobs| PG
  W -->|GEOSEARCH| RD
  API -->|SSE: status, location, ETA| C
```

## Data model

| Table | Holds | Key guarantee |
|---|---|---|
| `orders` | state, payment flag, rider | unique `(customer_id, idempotency_key)` |
| `riders` | capacity, active_orders | `CHECK active_orders <= capacity` |
| `offers` | who was asked, expiry | one pending and one accepted offer per order |
| `dispatch_jobs` | the queue | one job per order |
| `payment_events` | processed webhook ids | primary key stops replays |
| `order_events` | timeline | feeds support answers and delay reasons |

Redis: `riders:geo` (positions) and `riders:seen` (last ping).

## No double assignment, no over-capacity

1. Lock order everywhere: order, then offer, then rider.
2. Accept holds the order lock, checks the offer is pending and unexpired by the database clock,
   then runs `UPDATE riders ... WHERE active_orders < capacity`.
3. The dispatcher locks the rider and counts load plus open offers before offering.
4. Unique indexes and the CHECK constraint back this up if the code is ever wrong.

## More orders than riders

An order with no free rider stays in `dispatch_jobs` and is retried with a wider radius, every 2 s
rising to 5 s. The queue is served oldest first. When a delivery frees a rider, the longest-waiting
order within reach is offered to them inside the same transaction, so no worker can hand that space
to a newer order first. From 5 waiting orders ("surge") drops may be 3 km apart and still be batched,
instead of 1.5 km. `GET /api/ops/surge` shows demand against online riders.

## Limits on untrusted input

Bodies over 64 KB get 413. Money is range-checked before arithmetic. Rate limits apply to sign-in,
test-actor creation, support questions and order creation, and fail open if Redis is down.
An LLM answer is thrown away if it claims a stage the order has not reached, or quotes a number of
minutes that no tool returned.

## Known gaps

- A rider who accepts and then goes silent keeps the order. Reassignment is not built.
- A paid order that is cancelled is not refunded.
- The webhook accepts signatures up to 300 s old; repeats inside that window are stopped by the event id.

## Trade-offs

| Chosen | Instead of | Why, and the cost |
|---|---|---|
| Queue in Postgres | Redis Streams, Kafka | Enqueue commits with the status change, so no lost jobs. Polling adds up to 300 ms |
| Plain SQL | JPA | Every lock is visible |
| Positions only in Redis | Postgres rows | Cheap writes. A Redis restart loses positions until the next ping |
| Small JWT filter | Spring Security | Less to configure. No ready-made extras such as refresh tokens |
| SSE | WebSocket | Traffic is one way. Browsers reconnect on their own |
| Spring Boot 3.5 | Spring Boot 4 | 3.5 is what I could verify. Its free support has ended, so upgrading is the next step |
| Client-sent item prices | Menu service | Menus are out of scope. Not safe for production |
| Rule-based delay reasons | LLM | Same data, same answer |

## Scaling

- Location writes: two Redis writes per ping, no SQL. 10,000 riders at one ping per 5 s is
  2,000 pings per second. Next step: shard the GEO set by city.
- Dispatch workers can run on many servers, because jobs are claimed with `SKIP LOCKED`.
- SSE subscribers live in one server's memory. Running two servers needs Redis pub/sub
  between them. Not built.
