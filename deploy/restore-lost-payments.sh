#!/bin/bash
# One-off repair for O7: refunds stuck because payment-mock forgot the payment (it kept them in memory until #119).
#
#   deploy/restore-lost-payments.sh            show what would be restored (changes nothing)
#   deploy/restore-lost-payments.sh --apply    restore; checkout's refund job then finishes within ~15 s
#   VM: COMPOSE="docker compose -f docker-compose.yml -f deploy/docker-compose.prod.yml --profile apps" ...
#
# Only orders in REFUNDING whose success checkout has on record (a signed webhook or a reconciliation) are
# restored, as SUCCEEDED, which is what the provider had said. Existing payments are never touched, so it is
# safe to repeat. This crosses two services' schemas on purpose: a person's repair, never application code.
set -euo pipefail
COMPOSE=${COMPOSE:-"docker compose"}
END=ROLLBACK
if [ "${1:-}" = "--apply" ]; then END=COMMIT; fi
$COMPOSE exec -T postgres psql -v ON_ERROR_STOP=1 -U postgres -d blinkut <<SQL
BEGIN;
INSERT INTO payment.payments (payment_id, order_id, amount, status, settle_at, correlation_id, created_at)
SELECT o.payment_id, o.id::text, o.amount, 'SUCCEEDED', o.created_at, o.correlation_id, o.created_at
  FROM checkout.orders o
 WHERE o.status = 'REFUNDING'
   AND EXISTS (SELECT 1 FROM checkout.payment_events e
                WHERE e.order_id = o.id AND e.payment_id = o.payment_id AND e.outcome = 'SUCCEEDED')
ON CONFLICT DO NOTHING
RETURNING payment_id, order_id, amount, created_at;
$END;
SQL
