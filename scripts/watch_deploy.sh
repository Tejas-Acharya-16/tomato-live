#!/usr/bin/env bash
# Asks the live link five times a second until the command after the address has finished, and counts what failed.
#   bash scripts/watch_deploy.sh https://<live-link> bash deploy/azure.sh
set -euo pipefail
base=${1:?usage: watch_deploy.sh https://<live-link> <deploy command>}; shift
answers=$(mktemp)
while :; do
  curl -s -o /dev/null -m 10 -w '%{http_code}\n' "$base/health" >> "$answers" || true
  sleep 0.2
done & watcher=$!
"$@" || echo "the command failed"
kill "$watcher"
echo "requests during the deploy: $(wc -l < "$answers"), of which failed: $(grep -vc '^200$' "$answers" || true)"
