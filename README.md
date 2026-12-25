# Tomato Live

Order dispatch and live tracking backend. Java 21, Spring Boot, PostgreSQL, Redis.
API docs at `/docs`. Design notes in [ARCHITECTURE.md](ARCHITECTURE.md).

**Live demo:** open https://tomato-live-01605010.indiasouthcentral.cloudapp.azure.com and press "Run a live order". It drives one order through the public
API: a forged and a replayed payment, the nearest rider's offer, live tracking over SSE, and support.
Tick "First rider ignores the offer" to watch the 30 s timeout and the refused late accept.
It exists only with `EVAL_ENABLED=true`. Its two helper calls (`/api/demo/*`) create throwaway accounts and
stand in for the payment provider; that stand-in pays only orders of accounts the demo created.

## Run

```bash
cp .env.example .env      # fill in the values
docker compose up -d --build
curl localhost:8080/health
```

Tests (need Postgres and Redis): `docker compose up -d postgres redis && DB_PASSWORD=... mvn verify`

Load simulator (100 moving riders, 300 orders): `WEBHOOK_SECRET=... python3 scripts/simulate.py --orders 300 http://localhost:8080`

Contract and hostile-input check (needs `EVAL_ENABLED=true`):
`WEBHOOK_SECRET=... python3 scripts/contract_check.py --base http://localhost:8080 --slow`

Deploy to a fresh Ubuntu server with HTTPS: `./deploy/setup.sh <domain>`

Deploy to Azure from Cloud Shell (creates the server too): `WEBHOOK_SECRET=... bash deploy/azure.sh`

## Test logins

Created at startup when `DEMO_PASSWORD` is set: `customer@demo.tomato`, `restaurant@demo.tomato`,
`rider@demo.tomato`, `admin@demo.tomato`. `POST /api/auth/login` returns the token.
On the live link the password is `tomato-demo-2026` (test accounts only).

## Request bodies

| Endpoint | Body |
|---|---|
| `POST /api/orders` + `Idempotency-Key` | `{"restaurant_id","items":[{"name","qty","price"}],"drop":{"lat","lng"}}` (`drop` defaults to the customer's location) |
| `POST /api/orders/:id/status` | `{"status":"ACCEPTED"}` |
| `POST /api/riders/:id/location` | `{"lat","lng"}` |
| `POST /api/support/ask` | `{"question","order_id"}` (`order_id` defaults to the latest order) |

camelCase spellings (`restaurantId`, `orderId`) and `latitude`/`longitude` are accepted as well.
Ops (admin token): `GET /api/ops/delays` (why open orders are late), `GET /api/ops/surge`.

Live tracking: `GET /api/orders/:id/track` (SSE). Events `status` and `location`, each with
`order_id, status, rider_id, rider_location, eta_seconds`. Browsers may pass `?token=`.

Errors always look like `{"error":{"code":"...","message":"..."}}`.

## Feature status

Checked on 25 Dec 2026 on the live link (one Azure VM, 2 vCPU, 4 GB) and on a local Linux machine.
Every push also runs the tests and `contract_check.py` on GitHub.

| Item | How it was checked |
|---|---|
| M1 auth, roles, validation, one error format | `contract_check.py` |
| M2 state machine, idempotent create | `contract_check.py`, including 12 parallel creates with one key |
| M3 rider locations, offline after 60 s | `contract_check.py --slow` |
| M4 dispatch, 30 s offers, no double assignment | `DispatchRaceTest`, `contract_check.py --slow`, simulator |
| M5 SSE tracking with a falling ETA | `contract_check.py` |
| M6 signed webhook: forged, stale, changed and repeated | `contract_check.py`, `RulesTest` |
| M7 support answers, delay reasons | `contract_check.py` (template answers), `SupportToolLoopTest` (the tool conversation against a stand-in model), `SupportGuardTest`. `ask_support.py` on the live link: 6 of 6 answered by Gemini, including a Hinglish question and two trick questions |
| Bonus: batching, surge-aware queue, rate limiting | surge and rate limit in `contract_check.py`; `BatchingTest` |
| Demo page | Full run and the ignored-offer run in headless Chrome, desktop and phone width; full run on the live link |

## Measured

| What | Live link | Local machine |
|---|---|---|
| Orders assigned (`simulate.py`, 100 moving riders, 300 orders over 120 s) | 300 of 300 | 300 of 300 |
| Food ready to rider accepted, same run | p50 0.9 s, p95 1.4 s | p50 0.7 s, p95 1.1 s |
| Double assignments, capacity violations, errors | 0 | 0 |
| Contract and hostile-input checks (`contract_check.py --slow`) | 76 of 76 | 76 of 76 |

Simulated riders accept as soon as they see an offer. The live times include the network between
Azure Cloud Shell, where the script ran, and the server.

## What hostile testing broke, and the fix

| Found | Cause | Fix |
|---|---|---|
| A price of `1e100000000` kept a CPU core busy long after the client had given up | BigDecimal aligns scales by building every digit | Range and scale are checked before any arithmetic |
| `/%61pi/auth/login` had no rate limit | The filter compared the raw URI, the router the decoded one | Filters use the decoded path |
| Tracking someone else's order gave an empty 500 | A JSON error could not be written to an event-stream request | Error replies set their content type |
| A finished order's stream stayed open | Nothing closed it | Sends the state, then completes |
| With more orders than riders, a newer order could overtake an older one | Every waiting job retried on its own timer | A freed rider is offered the longest-waiting nearby order in the same transaction |

## AI usage log

| Date | Tool | What it did | What I did |
|---|---|---|---|
| 24 Dec | Claude | Designed the schema and wrote the first version of the code, tests and docs | (fill in) |
| 25 Dec | Claude | Wrote the hostile checks, found the problems in the table above and fixed them | (fill in) |
| 25 Dec | Claude | Built the demo page, its helper endpoints and the Azure deploy script | (fill in) |
| 25 Dec | Claude | Wrote the batching and AI conversation tests, relaxed an over-strict check on AI answers, isolated the tests | (fill in) |
| 25 Dec | Claude | Found that Gemini refuses calls from the Hong Kong region, moved the deployment to India, re-ran all checks | (fill in) |
