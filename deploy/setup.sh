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

wait_lock="-o DPkg::Lock::Timeout=300" # a new server may still be installing its own updates
command -v docker >/dev/null || { sudo apt-get $wait_lock update && sudo apt-get $wait_lock install -y docker.io docker-compose-v2; }

# Security updates may restart Docker at any hour. With this the containers keep running meanwhile.
if [ ! -f /etc/docker/daemon.json ]; then
  echo '{"live-restore": true}' | sudo tee /etc/docker/daemon.json >/dev/null
  sudo systemctl reload docker
fi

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
LLM_API_KEY=${LLM_API_KEY:-}
LLM_MODEL=gemini-3.5-flash-lite
DOMAIN=$domain
JAVA_OPTS=$java_opts
ENV
elif [ -n "${LLM_API_KEY:-}" ]; then
  sed -i "s|^LLM_API_KEY=.*|LLM_API_KEY=$LLM_API_KEY|" .env
fi

compose() { sudo docker compose --profile prod "$@"; }

# One server at a time, so the other one keeps answering. For a moment the old code runs on the new tables,
# so a migration may add things but never rename or remove what the running version still uses.
compose build app
for server in app:8080 app-2:8081; do
  name=${server%:*}
  echo "Starting $name..."
  compose up -d "$name"
  for try in $(seq 1 91); do
    curl -fs "http://127.0.0.1:${server#*:}/health" >/dev/null && break
    [ "$try" -le 90 ] || { echo "$name did not start, the other server still runs the old version. Logs:"; compose logs --tail 50 "$name"; exit 1; }
    sleep 2
  done
  sleep 3 # the load balancer looks every 2 s
done
compose up -d caddy
compose exec -T caddy caddy reload --config /etc/caddy/Caddyfile
# Every deploy leaves an old image and build files behind, until the disk is full.
sudo docker image prune -f >/dev/null
sudo docker builder prune -f --keep-storage 2GB >/dev/null 2>&1 || true
echo "Up. Open https://$(grep '^DOMAIN=' .env | cut -d= -f2)/docs"
