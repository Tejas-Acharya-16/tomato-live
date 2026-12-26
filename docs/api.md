# API notes

Every endpoint with its errors is in the [API docs](https://tomato-live-01605010.indiasouthcentral.cloudapp.azure.com/docs). This page holds what is easy to miss.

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
Browsers may pass `?token=`. A server that already has 2,000 viewers answers 503 `TOO_MANY_VIEWERS`. `GET /api/orders/:id`
has the same position and ETA, so ask that every few seconds instead, as the demo page does.

My orders: `GET /api/orders?status=&limit=20&before=` lists the caller's orders, newest first. `next` in the answer
is the `before` of the next page.

A cancelled order that was paid shows `refund`: `PENDING`, then `SENT`. The provider is a mock, no real money moves.

Any website may call `/api/**` (CORS), because access depends on the token and not on cookies.
The OpenAPI file is at `/openapi.json`.

Errors always look like `{"error":{"code":"...","message":"..."}}`.
