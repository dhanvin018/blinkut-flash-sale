#!/bin/bash
# Runs ON the VM (sent by CI through SSM Run Command). Usage: remote-deploy.sh <image-tag>
# Secrets come from SSM Parameter Store; nothing secret is passed in the command itself.
set -euo pipefail
TAG="$1"
export AWS_REGION=ap-south-1 AWS_DEFAULT_REGION=ap-south-1
cd /opt/blinkut

aws ssm get-parameter --name /blinkut/env --with-decryption --query Parameter.Value --output text > .env
echo "TAG=${TAG}" >> .env
echo "CADDYFILE_SHA=$(sha256sum deploy/Caddyfile | cut -d' ' -f1)" >> .env
chmod 600 .env

aws ssm get-parameter --name /blinkut/ghcr-token --with-decryption --query Parameter.Value --output text \
  | docker login ghcr.io -u dhanvin018 --password-stdin >/dev/null

COMPOSE="docker compose -f docker-compose.yml -f deploy/docker-compose.prod.yml --profile apps --profile obs"
$COMPOSE pull --quiet

# Databases first, then any role or schema a service added since the volume was created (idempotent).
# A failure here stops the deploy before any service is replaced.
$COMPOSE up -d --no-build --wait --wait-timeout 90 postgres postgres-inventory
$COMPOSE exec -T postgres sh -s < infra/postgres/init-main.sh

$COMPOSE up -d --no-build --remove-orphans

SITE=$(grep '^SITE_ADDRESS=' .env | cut -d= -f2)
for i in $(seq 1 60); do
  if curl -fsS --max-time 5 --resolve "${SITE}:443:127.0.0.1" "https://${SITE}/actuator/health" >/dev/null 2>&1; then
    echo "HEALTHY after $((i*5))s: https://${SITE}/actuator/health (tag ${TAG})"
    docker image prune -f >/dev/null
    $COMPOSE ps --format '{{.Service}}: {{.Status}}'
    # Meet the cold JVMs ourselves, before real users do (O24). Best effort: it must never fail a deploy.
    timeout 90 python3 deploy/warmup.py "$SITE" 60 || echo "warm-up did not finish (ignored)"
    # Capacity check on every deploy (8 GB VM shared by everything; OPTIMIZATIONS O20).
    free -m | awk 'NR<=2'
    docker stats --no-stream --format '{{.Name}} {{.MemUsage}} {{.CPUPerc}}' | sort
    exit 0
  fi
  sleep 5
done
echo "NOT HEALTHY after 300s"
$COMPOSE ps --format '{{.Service}}: {{.Status}}'
$COMPOSE logs --tail=40 gateway caddy
exit 1
