#!/usr/bin/env bash
# On a fresh Ubuntu server:
#   WEBHOOK_SECRET=<from the problem statement> ./deploy/setup.sh my-name.centralindia.cloudapp.azure.com
# Ports 80 and 443 must be open. Running it again keeps the existing .env and redeploys.
set -euo pipefail
cd "$(dirname "$0")/.."

mem_mb=$(awk '/MemTotal/ {print int($2/1024)}' /proc/meminfo)
if [ "$mem_mb" -lt 3000 ] && ! swapon --show | grep -q .; then
  sudo fallocate -l 2G /swapfile && sudo chmod 600 /swapfile && sudo mkswap /swapfile && sudo swapon /swapfile
  echo '/swapfile none swap sw 0 0' | sudo tee -a /etc/fstab >/dev/null
fi

command -v docker >/dev/null || { sudo apt-get update && sudo apt-get install -y docker.io docker-compose-v2; }

if [ ! -f .env ]; then
  domain=${1:?usage: ./deploy/setup.sh <domain that points at this server>}
  : "${WEBHOOK_SECRET:?set WEBHOOK_SECRET to the value in the problem statement}"
  java_opts=""
  [ "$mem_mb" -lt 2000 ] && java_opts="-Xmx384m"
  umask 077
  cat > .env <<ENV
DB_PASSWORD=$(openssl rand -hex 24)
JWT_SECRET=$(openssl rand -hex 32)
WEBHOOK_SECRET=$WEBHOOK_SECRET
EVAL_ENABLED=true
DEMO_PASSWORD=tomato-demo-2026
LLM_API_KEY=
LLM_MODEL=gemini-3.5-flash-lite
DOMAIN=$domain
JAVA_OPTS=$java_opts
ENV
fi

sudo docker compose --profile prod up -d --build
echo "Waiting for the API..."
for _ in $(seq 1 90); do
  curl -fs http://127.0.0.1:8080/health >/dev/null && { echo "Up. Open https://$(grep '^DOMAIN=' .env | cut -d= -f2)/docs"; exit 0; }
  sleep 2
done
echo "The API did not start. Logs:"; sudo docker compose logs --tail 50 app; exit 1
