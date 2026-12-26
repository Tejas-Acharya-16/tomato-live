#!/usr/bin/env bash
# Is the live link still fit to be judged? Needs no secret. Also the workflow "live link" under Actions.
#   bash scripts/live_check.sh https://<live-link>
set -euo pipefail
base=${1:?usage: live_check.sh https://<live-link>}
get() { curl -fsS --retry 5 --retry-all-errors --retry-delay 20 --max-time 30 "$@"; }
json() { python3 -c "import json,sys; d=json.load(sys.stdin); print($1)"; }

get "$base/health"; echo
contains() { [[ "$(get -L -H 'Accept: text/html,*/*' "$1")" == *"$2"* ]] || { echo "$1 does not contain '$2'"; exit 1; }; echo "$1: ok"; }
contains "$base/docs" "Swagger UI"
contains "$base/openapi.json" "/api/orders/{id}/track"
contains "$base/" "Start the dinner rush"

# Postgres, Redis and the test hooks: a rider comes online, a customer orders, and both can be read back.
# On Minicoy island: this rider never answers, so near a real order it would hold that order up for 30 s.
actors=$(get "$base/api/eval/actors" -H 'Content-Type: application/json' -d '{"riders":1,"restaurants":1,"customers":1,"near":{"lat":8.28,"lng":73.05}}')
rider=$(json "d['riders'][0]['id']" <<<"$actors")
get "$base/api/riders/$rider/location" -H "Authorization: Bearer $(json "d['riders'][0]['token']" <<<"$actors")" \
  -H 'Content-Type: application/json' -d '{"lat":8.28,"lng":73.05}'; echo
token=$(json "d['customers'][0]['token']" <<<"$actors")
order=$(get "$base/api/orders" -H "Authorization: Bearer $token" -H 'Content-Type: application/json' \
  -H "Idempotency-Key: live-check-$(date +%s)" -d "{\"restaurant_id\":\"$(json "d['restaurants'][0]['id']" <<<"$actors")\",\"items\":[{\"name\":\"idli\",\"qty\":1}]}")
get "$base/api/orders/$(json "d['id']" <<<"$order")" -H "Authorization: Bearer $token" | json "'order: ' + d['status']"

host=${base#https://}; host=${host%%/*}
end=$(echo | openssl s_client -connect "$host:443" -servername "$host" 2>/dev/null | openssl x509 -noout -enddate | cut -d= -f2)
days=$(( ($(date -d "$end" +%s) - $(date +%s)) / 86400 ))
echo "certificate: $days days left"
[ "$days" -ge 7 ]
