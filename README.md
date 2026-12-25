# Tomato Live

Order dispatch and live tracking backend. Java 21, Spring Boot, PostgreSQL, Redis.
API docs at `/docs`. Design notes in [ARCHITECTURE.md](ARCHITECTURE.md).

## Run

```bash
cp .env.example .env      # fill in the values
docker compose up -d --build
curl localhost:8080/health
```

Tests (need Postgres and Redis): `docker compose up -d postgres redis && DB_PASSWORD=... mvn verify`

Load simulator: `WEBHOOK_SECRET=... python3 scripts/simulate.py http://localhost:8080`

## Test logins

Created at startup when `DEMO_PASSWORD` is set: `customer@demo.tomato`, `restaurant@demo.tomato`,
`rider@demo.tomato`, `admin@demo.tomato`. `POST /api/auth/login` returns the token.

## Request bodies

| Endpoint | Body |
|---|---|
| `POST /api/orders` + `Idempotency-Key` | `{"restaurant_id","items":[{"name","qty","price"}],"drop":{"lat","lng"}}` (`drop` defaults to the customer's location) |
| `POST /api/orders/:id/status` | `{"status":"ACCEPTED"}` |
| `POST /api/riders/:id/location` | `{"lat","lng"}` |
| `POST /api/support/ask` | `{"question","order_id"}` (`order_id` defaults to the latest order) |

Live tracking: `GET /api/orders/:id/track` (SSE). Events `status` and `location`, each with
`order_id, status, rider_id, rider_location, eta_seconds`. Browsers may pass `?token=`.

Errors always look like `{"error":{"code":"...","message":"..."}}`.

## Feature status

Not yet verified on a live deployment. Update this table only after testing each row.

| Item | Code | Verified |
|---|---|---|
| M1 auth, roles, validation | yes | no |
| M2 state machine, idempotent create | yes | no |
| M3 rider locations, offline after 60 s | yes | no |
| M4 dispatch, 30 s offers, race safety | yes | locking design only |
| M5 SSE tracking with ETA | yes | no |
| M6 signed webhook | yes | no |
| M7 AI support, delay reasons | yes | no |
| G1 race tests, G2 simulator | yes | no |
| Bonus: batching, rate limiting | yes | no |

## AI usage log

| Date | Tool | What it did | What I did |
|---|---|---|---|
| 24 Dec | Claude | Designed the schema and wrote the first version of the code, tests and docs | (fill in) |
