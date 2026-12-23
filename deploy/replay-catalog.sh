#!/bin/bash
# Rebuild the catalog read model from the event log (M4 "replay from events", DECISIONS #90).
#   Local:  deploy/replay-catalog.sh
#   VM:     COMPOSE="docker compose -f docker-compose.yml -f deploy/docker-compose.prod.yml --profile apps" deploy/replay-catalog.sh
# Safe to run any time: inventory stays the source of truth, the catalog is only a copy. Browsing shows an
# empty or partial list for the few seconds the rebuild takes. Events older than the topic's retention
# (7 days, DECISIONS #67) are gone; StockSet carries absolute levels, so the last seed is enough.
set -euo pipefail
COMPOSE=${COMPOSE:-"docker compose --profile apps"}

echo "1/4 stop the catalog (a consumer group can only be moved while it has no members)"
$COMPOSE stop catalog-service

echo "2/4 empty the copy"
$COMPOSE exec -T postgres psql -v ON_ERROR_STOP=1 -U postgres -d blinkut -c "TRUNCATE catalog.product_stock"

echo "3/4 move the catalog's bookmark to the start of inventory.events"
$COMPOSE exec -T redpanda rpk group seek catalog-service --to start --topics inventory.events

echo "4/4 start the catalog; it re-reads every stock event (newest version wins)"
$COMPOSE start catalog-service
for i in $(seq 1 30); do
  sleep 2
  LAG=$($COMPOSE exec -T redpanda rpk group describe catalog-service 2>/dev/null | awk '/^TOTAL-LAG/ {print $2}')
  if [ "${LAG:-x}" = "0" ]; then
    ROWS=$($COMPOSE exec -T postgres psql -U postgres -d blinkut -tAc "SELECT count(*) FROM catalog.product_stock")
    echo "replay done after $((i*2))s: lag 0, ${ROWS} products"
    exit 0
  fi
done
echo "replay still running (lag ${LAG:-unknown}); check: $COMPOSE exec redpanda rpk group describe catalog-service"
