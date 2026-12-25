#!/usr/bin/env bash
# One order from payment to doorstep, with nothing but curl. Every request and answer is printed.
#   WEBHOOK_SECRET=<from the problem statement> bash scripts/tour.sh http://localhost:8080
set -euo pipefail
base=${1:-http://localhost:8080}
: "${WEBHOOK_SECRET:?set WEBHOOK_SECRET to the value the server uses}"

json() { python3 -c "import json,sys; d=json.load(sys.stdin); print($1)"; }
short() { python3 -c "import json,sys; d=json.load(sys.stdin); print('  ', json.dumps({k: v for k, v in d.items() if k in sys.argv[1].split(',')}))" "$1"; }
post() { # path, token, body, extra curl arguments
  local path=$1 token=$2 body=$3; shift 3
  curl -s -X POST "$base$path" -H "Authorization: Bearer $token" -H "Content-Type: application/json" -d "$body" "$@"
}
show="id,status,total,paid,rider_id,eta_seconds"

echo "1. Test accounts: one rider, one restaurant, one customer"
near="{\"lat\":$((RANDOM % 20 + 9)).$((RANDOM % 900 + 100)),\"lng\":$((RANDOM % 16 + 70)).$((RANDOM % 900 + 100))}" # an empty spot, away from other tests
actors=$(post /api/eval/actors "" "{\"riders\":1,\"restaurants\":1,\"customers\":1,\"near\":$near}")
rider=$(json "d['riders'][0]['id']" <<<"$actors");           rider_token=$(json "d['riders'][0]['token']" <<<"$actors")
restaurant=$(json "d['restaurants'][0]['id']" <<<"$actors"); restaurant_token=$(json "d['restaurants'][0]['token']" <<<"$actors")
customer_token=$(json "d['customers'][0]['token']" <<<"$actors")
echo "   near $near"

echo "2. The rider comes online: POST /api/riders/:id/location"
echo "   $(post "/api/riders/$rider/location" "$rider_token" "$near")"

echo "3. The customer orders: POST /api/orders"
key="tour-$RANDOM$RANDOM"
body="{\"restaurant_id\":\"$restaurant\",\"items\":[{\"name\":\"Masala dosa\",\"qty\":2,\"price\":90}]}"
created=$(post /api/orders "$customer_token" "$body" -H "Idempotency-Key: $key"); short $show <<<"$created"
order=$(json "d['id']" <<<"$created")
again=$(post /api/orders "$customer_token" "$body" -H "Idempotency-Key: $key" | json "d['id']")
echo "   the same request again gives the same order: $([ "$again" = "$order" ] && echo yes || echo NO)"

echo "4. The restaurant tries to accept before payment"
echo "   $(post "/api/orders/$order/status" "$restaurant_token" '{"status":"ACCEPTED"}')"

echo "5. The signed payment event: POST /api/payments/webhook"
event="{\"id\":\"evt_$key\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"$order\",\"amount\":180}}"
now=$(date +%s)
signature=$(printf '%s.%s' "$now" "$event" | openssl dgst -sha256 -hmac "$WEBHOOK_SECRET" | sed 's/.* //')
hook() { curl -s -X POST "$base/api/payments/webhook" -H "Content-Type: application/json" -H "X-Signature: t=$now,v1=$1" -d "$event"; }
echo "   forged:   $(hook "${signature//[0-9]/0}")"
echo "   genuine:  $(hook "$signature")"
echo "   replayed: $(hook "$signature")"

echo "6. The restaurant accepts and cooks"
post "/api/orders/$order/status" "$restaurant_token" '{"status":"ACCEPTED"}' | short $show
post "/api/orders/$order/status" "$restaurant_token" '{"status":"READY"}' | short $show

echo "7. The rider asks for offers: GET /api/riders/:id/offers"
offer=""
while [ -z "$offer" ]; do
  sleep 0.3
  offers=$(curl -s "$base/api/riders/$rider/offers" -H "Authorization: Bearer $rider_token")
  offer=$(json "d['offers'][0]['offer_id'] if d['offers'] else ''" <<<"$offers")
done
echo "   $offers"
post "/api/riders/$rider/offers/$offer/accept" "$rider_token" '{}' | short $show

echo "8. The customer asks support, then the rider delivers"
post /api/support/ask "$customer_token" '{"question":"Where is my order?"}' | short answer,status,delay_reason,tool_calls,source
post "/api/orders/$order/status" "$rider_token" '{"status":"PICKED_UP"}' | short $show
post "/api/orders/$order/status" "$rider_token" '{"status":"DELIVERED"}' | short $show
