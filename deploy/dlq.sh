#!/bin/bash
# Look at, replay or drop dead letters (ADR 0007).
#
#   deploy/dlq.sh list    <consumer>    what is waiting, and why
#   deploy/dlq.sh replay  <consumer>    send all waiting events back to their topic (fix the cause first)
#   deploy/dlq.sh discard <consumer>    stop showing them (they stay in the topic for 30 days)
#
#   <consumer>: inventory-service | checkout-service | catalog-service | notification-worker
#   VM: COMPOSE="docker compose -f docker-compose.yml -f deploy/docker-compose.prod.yml --profile apps" deploy/dlq.sh ...
#
# Replay is safe to repeat: every consumer ignores an event it has already handled. "Waiting" = after the
# bookmark (consumer group dlq-tool.<consumer>), which moves only after the broker accepted the re-send.
set -euo pipefail
COMPOSE=${COMPOSE:-"docker compose"}
ACTION=${1:-}
CONSUMER=${2:-}
case "$CONSUMER" in
  inventory-service|notification-worker) TARGET=order.events ;;
  checkout-service|catalog-service)      TARGET=inventory.events ;;
  *) sed -n '2,10p' "$0"; exit 2 ;;
esac
case "$ACTION" in list|replay|discard) ;; *) sed -n '2,10p' "$0"; exit 2 ;; esac
DLQ="$CONSUMER.dlq"
GROUP="dlq-tool.$CONSUMER"

broker() { $COMPOSE exec -T redpanda "$@"; }

# Partition 0: PARTITION LEADER EPOCH REPLICAS LOG-START-OFFSET HIGH-WATERMARK
read -r START END < <(broker rpk topic describe "$DLQ" -p | awk '$1 == "0" {print $(NF-1), $NF}')
[ -n "${END:-}" ] || { echo "cannot read topic $DLQ"; exit 1; }
SEEN=$(broker rpk group describe "$GROUP" 2>/dev/null | awk -v t="$DLQ" '$1 == t {print $3}' || true)
FROM=$START
if [[ "${SEEN:-}" =~ ^[0-9]+$ ]] && [ "$SEEN" -gt "$FROM" ]; then FROM=$SEEN; fi
COUNT=$((END - FROM))
echo "$DLQ: $COUNT waiting"
[ "$COUNT" -gt 0 ] || exit 0

bookmark() {
  broker bash -c "echo '$DLQ 0 $END' > /tmp/dlq-seek && rpk group seek '$GROUP' --to-file /tmp/dlq-seek --allow-new-topics" >/dev/null
}

case "$ACTION" in
  list)
    broker rpk topic consume "$DLQ" -p 0 -o "$FROM:$END" -f '#%o key=%k %h{%k=%v  }\n    %v\n' ;;
  replay)
    # Length-prefixed, so any key or value survives byte for byte, newlines included. Same key → same partition.
    SENT=$(broker bash -c "set -euo pipefail
      rpk topic consume '$DLQ' -p 0 -o '$FROM:$END' -f '%K{big32}%k%V{big32}%v' > /tmp/dlq-replay
      rpk topic produce '$TARGET' -f '%K{big32}%k%V{big32}%v' -o '%p@%o\n' < /tmp/dlq-replay | wc -l
      rm -f /tmp/dlq-replay")
    if [ "$SENT" -ne "$COUNT" ]; then
      echo "sent $SENT of $COUNT; bookmark not moved, safe to run again"; exit 1
    fi
    bookmark
    echo "replayed $SENT to $TARGET. Run 'list' again in a minute: an event that still fails comes back." ;;
  discard)
    bookmark
    echo "discarded $COUNT" ;;
esac
