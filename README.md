# Tomato Live

[![ci](https://github.com/Tejas-Acharya-16/tomato-live/actions/workflows/ci.yml/badge.svg)](https://github.com/Tejas-Acharya-16/tomato-live/actions/workflows/ci.yml)
[![live link](https://github.com/Tejas-Acharya-16/tomato-live/actions/workflows/live.yml/badge.svg)](https://github.com/Tejas-Acharya-16/tomato-live/actions/workflows/live.yml)

**Every ready order finds a rider, and only one.** Order dispatch and live tracking backend in Java 21, Spring Boot,
PostgreSQL and Redis.

**[Live demo](https://tomato-live-01605010.indiasouthcentral.cloudapp.azure.com)** · **[API docs](https://tomato-live-01605010.indiasouthcentral.cloudapp.azure.com/docs)** · **[Design notes](ARCHITECTURE.md)** · **[Proof](docs/proof.md)**

[![The demo page. First a dinner rush on a map: 30 orders placed, 30 delivered, 0 given to two riders. Then the same orders without the safety layers: 122 went to two riders. Then nine attacks on the API, each stamped Held](docs/demo.gif)](https://tomato-live-01605010.indiasouthcentral.cloudapp.azure.com)

<sub>One dinner rush, the test without the safety layers, then "Run all nine" attacks. Filmed on a test machine with two servers, played about three times faster. Map data © OpenStreetMap contributors.</sub>

## Do not take my word for it

[![The same 6,000 orders through four versions of the code. With both safety layers, only the locks or only the database rules, no order goes to two riders. With neither, 122 do.](docs/without-safety.png)](docs/proof.md#what-are-the-locks-and-the-database-rules-worth)

| Claim | How it was tested | Result |
|---|---|---|
| No order ever broke a rule | [`audit.sql`](scripts/audit.sql) works out from the raw history of the live link who carried what, and when. 13 rules, 27 Dec | 13,788 orders, 0 broken |
| Two safety layers against giving an order to two riders | The same rush 20 times with the locks removed, the database rules dropped, and both ([GitHub run](https://github.com/Tejas-Acharya-16/tomato-live/actions/runs/52076549341)) | With either layer 0 of 6,000 orders went to two riders; with neither 122 did |
| Every rule has a test that guards it | [`remove_rules.py`](scripts/proof/remove_rules.py) takes 25 rules out of the code, one at a time | 25 of 25 caught by the test that belongs to it |
| Old orders do not slow it down | The same rush on an empty database and with [one million old orders](scripts/proof/million.py), then all 33 reads 12 times each | p95 1.0 s both times, slowest read 42 ms |
| Success does not take it down | [5,000 customers](scripts/proof/viewers.py) want to watch their order at once, 1,000 more than the limit for 4 GB of memory | 4,000 watch, all 28,000 positions arrive, 1,000 get a clear 503, no other request fails |
| No request crashes it | [Schemathesis](scripts/fuzz.py), a tool that knows only the API description, invents requests in all four roles | 25,516 requests, no 500 and no answer that differs from the description |
| Two scanners find no usable hole | GitHub's CodeQL and the scanner Trivy ([run](https://github.com/Tejas-Acharya-16/tomato-live/actions/runs/52076549341)) | 0 findings in the code, 0 known holes in libraries and system packages, no exceptions |
| The tests can be trusted | [All 45 tests, 60 times](scripts/proof/repeat_tests.sh), each time on an empty database | 60 of 60 passed |
| Any part may die at any moment | [1,304 random failures](scripts/proof/chaos.py) in 12 machine hours ([run](https://github.com/Tejas-Acharya-16/tomato-live/actions/runs/52076576420)): servers, PostgreSQL, Redis and load balancer killed or frozen, also several in a row | 90,480 of 90,480 orders delivered, each by the rider who was promised it |
| Also on the live link | One of its two servers killed in the middle of 300 orders ([`crash_test.sh`](scripts/crash_test.sh)) | 300 of 300 found a rider, no client saw an error |
| Even a new major version goes unnoticed | Spring Boot 3.5 replaced by 4.2 on a running system in the middle of 500 orders ([rehearsal](https://github.com/Tejas-Acharya-16/tomato-live/actions/runs/52071103459)) | 500 of 500 found a rider, 0 requests failed, a retry of an older order got the same order back |
| A deploy goes unnoticed | The live link called without a pause while both servers were replaced ([`watch_deploy.sh`](scripts/watch_deploy.sh)) | 607 requests, 0 failed |

More about each, with all numbers: **[docs/proof.md](docs/proof.md)**. You can start the experiments yourself in a fork: Actions, `proof`.

## How it works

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

Five decisions that shaped it:

1. **The queue lives in PostgreSQL.** "Food is ready" and "find a rider" are saved in one transaction, so a crash
   between the two cannot lose an order. A separate broker could.
2. **A rider who gets free is given the order that has waited longest nearby,** in the same transaction. A newer
   order cannot take that rider first.
3. **Riders who went quiet are asked last.** After four missed pings the phone has probably lost the network, and an
   offer that nobody reads costs the food 30 seconds.
4. **The ETA follows the rider's real stops.** The second customer on a shared trip is told about the first stop.
5. **The AI finds the words, never the facts.** It has three read-only tools. An answer that names a stage the order
   has not reached is thrown away and replaced by the plain facts.

Why each one, what it costs, and what happens when a part fails: [ARCHITECTURE.md](ARCHITECTURE.md).

## The live demo

It starts by itself and plays the people. The server makes every decision through its public API.

- **The dinner rush:** 30 orders and 12 riders in under a minute. At the end the page reads each order back and
  checks that exactly one rider had it.
- **Follow one order:** every call written out, live tracking and support.
- **This link, right now:** riders online, orders waiting, and which of the two servers answered.
- **Try to break it:** nine attacks, one click each: ten equal orders at once, 24 taps on one offer by three
  riders, an accept after 30 s, a forged and a repeated payment, five cancellations at once, an unpaid order,
  a stranger, and a lie for the AI.

The page exists only with `EVAL_ENABLED=true`. Its helper calls (`/api/demo/*`) create throwaway accounts and stand in
for the payment provider, for orders of those accounts only.

## Run

```bash
cp .env.example .env      # fill in the values
docker compose up -d --build
curl localhost:8080/health
```

| To do this | Run |
|---|---|
| See one order from payment to doorstep with nothing but curl | `WEBHOOK_SECRET=... bash scripts/tour.sh http://localhost:8080` |
| Run the 45 tests | `docker compose up -d postgres redis && DB_PASSWORD=... mvn verify` |
| Check the contract and hostile input, 114 checks | `WEBHOOK_SECRET=... python3 scripts/contract_check.py --base http://localhost:8080 --slow` |
| Let a tool invent thousands of requests | `pip install schemathesis && DEMO_PASSWORD=... python3 scripts/fuzz.py http://localhost:8080` |
| Put on load: 100 moving riders, 300 orders | `WEBHOOK_SECRET=... python3 scripts/simulate.py --orders 300 http://localhost:8080` |
| Send riders who ignore offers, accept too late or steal | `WEBHOOK_SECRET=... python3 scripts/odd_riders.py http://localhost:8080` |
| Audit the database afterwards | `docker compose exec -T postgres psql -U postgres tomato < scripts/audit.sql` |
| Measure location writes | `java scripts/PingLoad.java http://localhost:8080` |
| Set up a server with HTTPS (Ubuntu, 4 GB), or update it without downtime | `./deploy/setup.sh <domain>` |
| Do the same on Azure, from Cloud Shell | `WEBHOOK_SECRET=... bash deploy/azure.sh` |

On every push GitHub follows these steps on a clean machine, sets up both servers, deploys a second time under
requests, kills one server in the middle of 100 orders, and lets the tool invent requests.

## Test logins

Created at startup when `DEMO_PASSWORD` is set: `customer@demo.tomato`, `restaurant@demo.tomato`,
`rider@demo.tomato`, `admin@demo.tomato`. `POST /api/auth/login` returns the token.
On the live link the password is `tomato-demo-2026` (test accounts only).
Request bodies, tracking messages and paging: [docs/api.md](docs/api.md).

## Feature status

Everything below works on the live link (one Azure VM, 2 vCPU, 4 GB, two app servers), checked on 25 to 27 Dec 2026.

| Item | How it was checked |
|---|---|
| M1 auth, roles, validation, one error format | `contract_check.py` |
| M2 state machine, idempotent create | `OrderRulesTest` (all 36 pairs of states, 20 parallel creates with one key), `contract_check.py` |
| M3 rider locations, offline after 60 s | `contract_check.py --slow` |
| M4 dispatch, 30 s offers, no double assignment | `DispatchRaceTest`, `QueueTest`, `contract_check.py --slow`, `simulate.py`, `odd_riders.py` |
| M5 SSE tracking with a falling ETA, right on shared trips too | `EtaTest`, `contract_check.py`, also with the customer on another server |
| M6 signed webhook: forged, stale, changed and repeated | `contract_check.py`, `RulesTest` |
| M7 support answers, delay reasons | `SupportToolLoopTest`, `AnswerCheckTest`, `contract_check.py`. `ask_support.py` on the live link: 9 of 9 answered by Gemini, in English and Hinglish |
| Bonus: order batching | Run the dinner rush, the bill counts trips with two orders. `BatchingTest` |
| Bonus: surge-aware dispatch | From 5 waiting orders, drops up to 3 km apart are batched instead of 1.5 km. `GET /api/ops/surge` (admin) |
| Bonus: rate limiting | More than 60 sign-ins in a minute: 429, and `Retry-After` says how long. The minute slides, so there is no second burst. `RateLimiterTest` |
| Refunds: once per order, tried again after a failure | `RefundTest`, `contract_check.py`. The provider is a mock, no real money moves |
| "My orders": own orders only, stable pages | `contract_check.py` |

## Measured on the live link

| What | Result |
|---|---|
| 300 orders over 120 s, 100 moving riders | 300 of 300, food ready to rider accepted p50 0.7 s, p95 1.0 s |
| The server's part of that, food ready to first offer (`latency.sql`) | p50 0.01 s, p95 0.01 s. The rest is the test riders, who look once a second |
| 200 orders within 10 s, as many as the riders can carry | 200 of 200 in three runs, p95 1.1 s |
| 300 orders within 10 s, 100 more than the riders can carry | 300 of 300 in three runs, p95 3.3 s |
| 300 orders, one of the two servers killed after a minute | 300 of 300, 0 errors seen by clients, p95 1.0 s, the server back after 9 s |
| Seven kinds of misbehaving riders (`odd_riders.py`) | every order that could find a rider found exactly one; all 32 late and 943 stolen accepts refused |
| Location pings per second, sent from the same 2 cores | 3,858 and 4,318 in two runs of 60 s, p99 under 56 ms. 10,000 riders send 2,000 |
| Machine rebooted without warning | back in 22 s by itself |

The brief's 50,000 orders a day are 0.6 a second on average; the 200 in 10 s are 20 a second.

## What broke on the way

Seven of the 39 faults that hostile testing found. [All of them](docs/findings.md).

| Found | Cause | Fix |
|---|---|---|
| A second load test at the same place, 25 s after the first: p95 30.9 s instead of 1 s | The first test's riders had stopped answering but count as online for 60 s, and each was given 30 s to accept | Riders who missed four pings are asked after all others; p95 1.0 s in the same test |
| With 9,000 customers watching one server, it answered nobody any more, payments included | Each stream holds one of Tomcat's 8,192 connections and 115 KB | 2,000 viewers per server. The next one gets a 503 and asks for the order every 3 s instead |
| Redis and one server died together, and the other server could not find Redis any more: for up to 64 s, and with Spring Boot 4 for 10 minutes | Docker gave Redis a new address. Java remembers the old one for 30 s, the newer Redis client for as long as Docker's DNS allows, 600 s | Both ask again after 1 s: 2.3 s at worst in 451 tries. Found because 3 of 472 rounds of random failures went wrong |
| With a million old orders, one list was fast five times and then took 1.9 s | After five calls PostgreSQL settles on one plan for every state, and that one cannot use the small index of open orders | The state is written into the query: 6 ms |
| A rider with a valid token got a 401, about once in four restarts | The JWT library loads its JSON parts on first use, and two first requests at the same moment broke that. The filter called every exception "invalid token" | One thread loads them at startup, and only a bad token is a 401. 26 restarts under load without one |
| The AI said "I cannot confirm it was delivered" for an order still in the kitchen | True, but a customer in a hurry reads "was delivered" | An answer that names a stage the order has not reached is replaced by the plain facts, and the prompt says so too |
| A price of `1e100000000` kept a CPU core busy long after the client had given up | BigDecimal aligns scales by building every digit | Range and scale are checked before any arithmetic |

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
| 26 Dec | Found that riders who had left still got offers, wrote the audit of the whole history, measured what the locks and the database rules are worth, shortened this README |
| 27 Dec | Tested with a million old orders and with thousands of customers watching at once, fixed the three faults this showed, gave each fix a test. Let a foreign tool invent requests, fixed the 500 it found on every endpoint and every gap in the API description. Fixed two servers that got in each other's way when started together. Ran two security scanners and closed 188 known holes in libraries and system packages, most of them by moving from Spring Boot 3.5 to 4.2. Let random failures hit the whole setup for hours, which showed that a server could look for Redis at an old address, and fixed that. Put the proof on the live page, next to the numbers of the final version |

My part: I brought the brief and the scoring rules, chose Java, set up the Azure account and the Gemini key,
asked for a real frontend next to the API, and sent it back for further rounds of review after the first version worked.
