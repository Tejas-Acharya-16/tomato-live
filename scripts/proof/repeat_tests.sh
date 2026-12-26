#!/usr/bin/env bash
# Runs all tests many times, each time on an empty database, to find those that fail only now and then.
# A run that hangs prints what every thread was doing.
#   DB_PASSWORD=... bash scripts/proof/repeat_tests.sh 15
set -uo pipefail
cd "$(dirname "$0")/../.."
times=${1:-15} bad=0
export PGPASSWORD=${DB_PASSWORD:-postgres} DB_URL=jdbc:postgresql://localhost:5432/proof_repeat
redis=${REDIS_URL:-redis://localhost:6379} log=$(mktemp)
for n in $(seq 1 "$times"); do
  psql -q -h localhost -U postgres -c 'DROP DATABASE IF EXISTS proof_repeat WITH (FORCE)' -c 'CREATE DATABASE proof_repeat' 2>/dev/null
  export REDIS_URL=$redis/$((n % 16))
  start=$SECONDS
  mvn -B test > "$log" 2>&1 & tests=$!
  while kill -0 $tests 2>/dev/null; do
    if [ $((SECONDS - start)) -gt 150 ]; then
      echo "run $n hangs"; tail -5 "$log"
      for java in $(pgrep -f surefire); do
        jcmd "$java" Thread.dump_to_file -overwrite /tmp/threads.txt >/dev/null 2>&1 && cat /tmp/threads.txt
      done
      pkill -9 -f surefire
    fi
    sleep 1
  done
  if wait $tests; then echo "run $n: $(grep 'Tests run:' "$log" | tail -1), $((SECONDS - start)) s"
  else bad=$((bad + 1)); echo "run $n FAILED"; grep -E 'ERROR|FAILURE' "$log" | head -20; fi
done
echo "$((times - bad)) of $times runs passed"
exit $((bad > 0))
