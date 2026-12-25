#!/usr/bin/env bash
# Kills one of the two servers in the middle of 300 orders. Every order must still find its rider, and no
# client may see an error. The rest of the command line is how to get a shell on the machine:
#   WEBHOOK_SECRET=... bash scripts/crash_test.sh https://<live-link> ssh azureuser@<address>
set -euo pipefail
base=${1:?usage: crash_test.sh https://<live-link> ssh <user>@<address>}; shift
python3 "$(dirname "$0")/simulate.py" --orders 300 "$base" & simulator=$!
sleep 60
"$@" 'server=$(sudo docker ps -qf name=app-2)
  sudo kill -9 "$(sudo docker inspect -f "{{.State.Pid}}" "$server")"
  echo "server-2 killed at $(date +%T)"
  until curl -fs http://127.0.0.1:8081/health >/dev/null; do sleep 0.5; done
  echo "server-2 back at   $(date +%T), restarted by Docker"'
wait "$simulator"
