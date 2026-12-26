# Tomato Live

[![ci](https://github.com/Tejas-Acharya-16/tomato-live/actions/workflows/ci.yml/badge.svg)](https://github.com/Tejas-Acharya-16/tomato-live/actions/workflows/ci.yml)
[![live link](https://github.com/Tejas-Acharya-16/tomato-live/actions/workflows/live.yml/badge.svg)](https://github.com/Tejas-Acharya-16/tomato-live/actions/workflows/live.yml)

Order dispatch and live tracking backend. Java 21, Spring Boot, PostgreSQL, Redis.

**[Live demo](https://tomato-live-01605010.indiasouthcentral.cloudapp.azure.com)** ·
**[API docs](https://tomato-live-01605010.indiasouthcentral.cloudapp.azure.com/docs)** ·
**[Design notes](ARCHITECTURE.md)**

[![The demo page. First a dinner rush on a map: 30 orders placed, 30 delivered, 0 given to two riders. Then nine attacks on the API, each stamped Held](docs/demo.gif)](https://tomato-live-01605010.indiasouthcentral.cloudapp.azure.com)

<sub>One dinner rush, then "Run all nine" attacks. Filmed on a test machine running this repo with two servers, played about three times faster. Map data © OpenStreetMap contributors.</sub>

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

The page starts by itself:

- **The dinner rush:** 30 orders and 12 riders in under a minute, with every step counted. At the end the page
  reads each order back from the server and checks that exactly one rider had it.
- **Follow one order:** every call written out, live tracking over SSE, and support.
- **This link, right now:** riders online, orders waiting, time to the first offer, and which of the two servers
  answered (`GET /api/ops/now` and the `X-Served-By` header).
- **Try to break it:** nine attacks, one click each: ten equal orders at once, 24 taps on one offer by three
  riders, an accept after 30 s, a forged and a repeated payment, five cancellations at once, an unpaid order,
  a stranger, and a lie for the AI.

The page plays the people; the server makes every decision through its public API. It exists only with
`EVAL_ENABLED=true`. Its two helper calls (`/api/demo/*`) create throwaway accounts and stand in for the
payment provider; that stand-in pays only orders of accounts the demo created.

## Run

```bash
cp .env.example .env      # fill in the values
docker compose up -d --build
curl localhost:8080/health
```

One order from payment to doorstep with nothing but curl, every answer printed:
`WEBHOOK_SECRET=... bash scripts/tour.sh http://localhost:8080`

Tests (need Postgres and Redis): `docker compose up -d postgres redis && DB_PASSWORD=... mvn verify`

Load simulator (100 moving riders, 300 orders): `WEBHOOK_SECRET=... python3 scripts/simulate.py --orders 300 http://localhost:8080`

Riders who ignore offers, accept too late, tap from four phones or steal offers:
`WEBHOOK_SECRET=... python3 scripts/odd_riders.py http://localhost:8080`

Location write speed: `java scripts/PingLoad.java http://localhost:8080`

Contract and hostile-input check (needs `EVAL_ENABLED=true`):
`WEBHOOK_SECRET=... python3 scripts/contract_check.py --base http://localhost:8080 --slow`

Is the live link healthy? `bash scripts/live_check.sh https://<live-link>` (also the workflow `live link` under Actions)

Kill one of the two live servers in the middle of 300 orders: `bash scripts/crash_test.sh https://<live-link> ssh <user>@<address>`

Deploy to a fresh Ubuntu server (4 GB) with HTTPS and two servers behind a load balancer: `./deploy/setup.sh <domain>`.
Running it again replaces one server at a time, so the link stays up. On every push GitHub follows this README on a
clean machine, up to this step, and fails if one request fails during the second deploy. Watch it on the live link:
`bash scripts/watch_deploy.sh https://<live-link> bash deploy/azure.sh`

Deploy to Azure from Cloud Shell (creates the server too): `WEBHOOK_SECRET=... bash deploy/azure.sh`

## Test logins

Created at startup when `DEMO_PASSWORD` is set: `customer@demo.tomato`, `restaurant@demo.tomato`,
`rider@demo.tomato`, `admin@demo.tomato`. `POST /api/auth/login` returns the token.
On the live link the password is `tomato-demo-2026` (test accounts only).

## Bonus features, and how to see each one

| Feature | See it on the live link |
|---|---|
| Order batching | Run the dinner rush: the bill at the end counts trips that carried two orders at once. Or give one rider two ready orders with drops under 1.5 km apart |
| Surge-aware dispatch | `GET /api/ops/surge` (admin token) during a rush: waiting orders against online riders. From 5 waiting orders, drops up to 3 km apart are batched |
| Rate limiting | Send more than 60 sign-ins in one minute: 429, and `Retry-After` says exactly how long. The minute slides, so there is no second burst when the clock strikes. A made-up `X-Forwarded-For` does not help |

## Request bodies

| Endpoint | Body |
|---|---|
| `POST /api/orders` + `Idempotency-Key` | `{"restaurant_id","items":[{"name","qty","price"}],"drop":{"lat","lng"}}` (`drop` defaults to the customer's location, an item without a price costs 100) |
| `POST /api/orders/:id/status` | `{"status":"ACCEPTED"}` |
| `POST /api/riders/:id/location` | `{"lat","lng"}` |
| `POST /api/support/ask` | `{"question","order_id"}` (`order_id` defaults to the latest order) |

camelCase spellings (`restaurantId`, `orderId`) and `latitude`/`longitude` are accepted as well.
Ops (admin token): `GET /api/ops/delays` (why open orders are late), `GET /api/ops/surge`,
`POST /api/ops/orders/:id/reassign` (the rider never came).

Live tracking: `GET /api/orders/:id/track` (SSE). Every `data:` line is JSON with
`type` (`status` or `location`), `order_id, status, rider_id, rider_location, eta_seconds`.
Browsers may pass `?token=`.

My orders: `GET /api/orders?status=&limit=20&before=` lists the caller's orders, newest first. `next` in the answer
is the `before` of the next page.

A cancelled order that was paid shows `refund`: `PENDING`, then `SENT`. The provider is a mock, no real money moves.

Any website may call `/api/**` (CORS), because access depends on the token and not on cookies.
The OpenAPI file is at `/openapi.json`.

Errors always look like `{"error":{"code":"...","message":"..."}}`.

## Feature status

Checked on 25 and 26 Dec 2026 on the live link (one Azure VM, 2 vCPU, 4 GB, two app servers since the 26th) and on a local Linux machine.
Every push also runs the tests and `contract_check.py` on GitHub, with two servers: calls go to one, tracking to the other.
Then one of them is killed in the middle of 100 orders.

| Item | How it was checked |
|---|---|
| M1 auth, roles, validation, one error format | `contract_check.py` |
| M2 state machine, idempotent create | `OrderRulesTest` (all 36 pairs of states, 20 parallel creates with one key), `contract_check.py` |
| M3 rider locations, offline after 60 s | `contract_check.py --slow` |
| M4 dispatch, 30 s offers, no double assignment | `DispatchRaceTest`, `QueueTest`, `contract_check.py --slow`, `simulate.py`, `odd_riders.py` |
| M5 SSE tracking with a falling ETA, right on shared trips too | `EtaTest`, `contract_check.py`, also with the customer on another server (`--track-from`) |
| M6 signed webhook: forged, stale, changed and repeated | `contract_check.py`, `RulesTest` |
| Refunds: once per order, tried again after a failure, also when the money arrives after the cancellation | `RefundTest`, `contract_check.py` |
| "My orders": own orders only, stable pages, filter by status | `contract_check.py` |
| M7 support answers, delay reasons | `contract_check.py` (template answers), `SupportToolLoopTest` (the tool conversation against a stand-in model), `AnswerCheckTest`. `ask_support.py` on the live link, three runs: 18 of 18 answered by Gemini. With `--late`, 9 of 9 and then the true reason for an order that nobody had taken for 2 minutes; the nine include a trick question in Hinglish and two about the refund of a cancelled order |
| Bonus: batching, surge-aware queue, rate limiting | `contract_check.py` (all three), `BatchingTest`, `RateLimiterTest` |
| A crash loses nothing | `simulate.py` through the load balancer while a server is killed: on every push to GitHub, and `crash_test.sh` on the live link |
| Demo page | Dinner rush, single order, all nine attacks and switching between them in headless Chrome, desktop and phone width |

## Measured

| What | Live link | Local machine |
|---|---|---|
| Orders assigned (`simulate.py`, 100 moving riders, 300 orders over 120 s) | 300 of 300 | 300 of 300 |
| Food ready to first offer, same run, read from the database (`latency.sql`) | p50 0.01 s, p95 0.01 s | p50 under 0.01 s, p95 0.01 s |
| Food ready to rider accepted, seen by the test riders | p50 0.7 s, p95 1.0 s | p50 0.7 s, p95 1.0 s |
| 200 orders within 10 s, as many as the riders can carry | 200 of 200 in three runs, p95 1.1 s | 200 of 200, p95 1.0 s |
| 300 orders within 10 s, 100 more than the riders can carry | 300 of 300 in three runs, p95 3.4 s, 3.4 s and, right after a restart, 5.9 s | 300 of 300, p95 3.2 s, right after a restart 6.2 s |
| Riders who ignore offers, accept too late, tap from four phones, steal offers, never deliver (`odd_riders.py`, 7 scenarios) | every order that could find a rider found exactly one, all 30 late and 940 stolen accepts refused | the same |
| 1,000 orders, 300 riders, 120 s | not run | 1,000 of 1,000, p95 1.0 s |
| Double assignments, capacity violations, errors in all of these runs | 0 | 0 |
| Contract and hostile-input checks (`contract_check.py --slow`) | 111 of 111 | 111 of 111, also with tracking on a second server |
| 300 orders, one of the two servers killed after a minute (`crash_test.sh`) | 300 of 300, 0 errors seen by clients, p95 1.3 s, the server back after 9 s | 300 of 300, 0 errors, with the other server restarted in the same run |
| Same load, one of two servers killed and Redis wiped halfway | not run | 300 of 300, 0 violations |
| Location pings per second (`PingLoad.java`, 64 clients on the same 2 cores) | 3,858 and 4,318 in two runs of 60 s, p99 under 56 ms | 5,962, p99 34 ms |
| A deploy of a new version, watched from outside (`watch_deploy.sh`) | 184 requests, 0 failed | not run |
| Machine rebooted without warning | back in 22 s by itself | not run |

Simulated riders look for offers once a second and accept at once, so most of the time to "accepted" is theirs.
10,000 riders send 2,000 pings a second. The first ping run on the live server, 20 s right after a restart and
through Docker's port proxy, gave only 1,068; the two above ran for 60 s inside the Docker network.
200 orders in 10 s are 20 a second; the 50,000 a day of the brief are 0.6 a second on average. In the burst of 300, a
hundred orders have to wait until a rider has finished.

## What hostile testing broke, and the fix

| Found | Cause | Fix |
|---|---|---|
| A price of `1e100000000` kept a CPU core busy long after the client had given up | BigDecimal aligns scales by building every digit | Range and scale are checked before any arithmetic |
| `/%61pi/auth/login` had no rate limit | The filter compared the raw URI, the router the decoded one | Filters use the decoded path |
| Tracking someone else's order gave an empty 500 | A JSON error could not be written to an event-stream request | Error replies set their content type |
| A finished order's stream stayed open | Nothing closed it | Sends the state, then completes |
| With more orders than riders, a newer order could overtake an older one | Every waiting job retried on its own timer | A freed rider is offered the longest-waiting nearby order in the same transaction |
| That order was still skipped now and then; GitHub's slower machine showed it | `SKIP LOCKED`: another worker was retrying it at that moment | The worker waits for the lock and looks again |
| Dispatch ran inside the request that marked an order delivered | It was the easiest place to reuse the freed rider | The request only queues the freed rider; a worker does the rest |
| One order that always failed could stop all dispatch | The queue is oldest first, so it was picked again at once, forever | A failed order moves back 10 s |
| With Redis stopped, reading an order failed, and requests could hang for 60 s | Rider position was treated as required; default timeouts | Orders are shown without a position; 2 s and 5 s timeouts, then 503 |
| A restart took 32 s while anybody was tracking an order | Shutdown waited for streams that never end | Streams are closed first; now under 1 s |
| A test restaurant could be 1.5 km from the point the tester asked for | Positions were scattered around `near` | Restaurants stand exactly at `near`, so "the nearest rider" is the one the tester expects |
| A strict SSE client failed on the keep-alive line | It was sent as data that is not JSON | It is an SSE comment, which clients skip |
| The AI said "I cannot confirm it was delivered" for an order still in the kitchen | True, but a customer in a hurry reads "was delivered" | An answer that names a stage the order has not reached is replaced by the plain facts, and the prompt says so too |
| "Why is it taking so long?" sometimes got the template although the AI was up | The model read the three tools one at a time and had no turn left to answer | One more turn; `theModelMayReadEveryToolOneAtATime` fails without it |
| With two servers, a customer on one missed every change made on the other | Streams live in one server's memory | Changes and pings go through Redis pub/sub; a lost message is made up for within 5 s |
| With that, a server no longer started while Redis was down | Subscribing was part of starting | It subscribes when Redis answers |
| A ready order waited up to 0.3 s for its first offer | Workers slept between two looks at an empty queue | The commit wakes a worker; p95 went from 0.29 s to 0.01 s |
| Two customers on one trip got the same ETA, 158 s, though the second waits three times as long | The ETA knew only one order | It follows the rider's stops; the second one's time falls when the first is delivered |
| Food that had been cooking for 85 minutes was "2 minutes away" | A countdown with a floor | Once late, expect another quarter of the time already taken |
| A second load test at the same place, 25 s after the first: p95 30.9 s instead of 1 s | The first test's riders had stopped answering but count as online for 60 s, and each was given 30 s to accept | Riders who missed four pings are asked after all others; p95 1.0 s in the same test |
| A rider with a valid token got a 401, about once in four restarts | The JWT library loads its JSON parts on first use, and two first requests at the same moment broke that. The filter called every exception "invalid token" | One thread loads them at startup, and only a bad token is a 401. 26 restarts under load without one |
| With two servers, the demo's payment was refused half the time | Its customers were remembered in one server's memory | They are in Redis |
| A NUL character in a name, a sign-in, an item or a payment id gave a 500 | JSON allows it, PostgreSQL does not | What PostgreSQL calls a "data exception" is answered with 400, in one place |
| `{"status": 1}` accepted an order | Jackson read the number as a position in the list of states | Numbers are refused, and the error lists what is allowed |
| A URL with `%00` got an HTML error page | Tomcat refuses it before Spring sees it | Tomcat's own errors use the same JSON |
| One wrong counter could have stopped all dispatch | Giving a rider's place back failed, was rolled back and tried again first, forever | The counter stops at zero and the queue goes on. Found by a new test, never seen live |
| No security headers | Nobody had looked | Set on every reply, checked from outside |
| Every closed tracking page logged a stack trace | A client leaving was handled as an unknown error | It is expected and ignored; container logs are capped |

## AI usage log

Claude (Opus and Sonnet) wrote the code, the tests and these documents, in one long conversation that I directed.

| Date | What Claude did |
|---|---|
| 24 Dec | Designed the schema and wrote the first version of the code, tests and docs |
| 25 Dec | Wrote the hostile checks, found the problems in the table above and fixed them |
| 25 Dec | Built the demo page, its helper endpoints and the Azure deploy script |
| 25 Dec | Wrote the batching and AI conversation tests, relaxed an over-strict check on AI answers, isolated the tests |
| 25 Dec | Found that Gemini refuses calls from the Hong Kong region, moved the deployment to India, re-ran all checks |
| 25 Dec | Reviewed the code against the brief again, stopped servers and databases under load, fixed what broke, rebuilt the demo page |
| 25 Dec | Read the brief as an outside tester would, documented every endpoint in `/docs`, fixed the test hooks and the SSE format, wrote the curl tour |
| 25 Dec | Made tracking work across servers, woke the workers on commit, added the 3-hourly check of the live link |
| 25 Dec | Rebuilt the first screen of the demo page and added eight attacks |
| 25 Dec | Scored the project as a strict judge would, fixed the ETA, checked Hindi answers, added security headers and race checks, measured pings on the live server |
| 25 Dec | Added refunds through a queue and the order list, with their tests and a ninth attack |
| 25 Dec | Rewrote the assistant's instructions so that it talks in everyday words, extended its Hindi checks to refunds |
| 26 Dec | Added a second live server, a load balancer and deploys without downtime, killed servers under load and fixed the two problems this showed, replaced the rate limiter, added the numbers for operations |
| 26 Dec | Read every class again as an interviewer would, moved SQL out of a controller and the answer checks into a class of their own, sent more broken input, wrote the misbehaving riders |
| 26 Dec | Removed 22 rules from the code one at a time to see whether a test notices. Ten went unnoticed, so wrote nine tests; every one of the 22 is noticed now |

My part: I brought the brief and the scoring rules, chose Java, set up the Azure account and the Gemini key,
asked for a real frontend next to the API, and sent it back for further rounds of review after the first version worked.
