-- ADR 0003 saga jobs (Claude, build mode, 2026-12-23). The payment-timeout job and the refund job pick
-- "orders in status X, least recently touched first" (OrderRepository.staleInStatus): a job that can't
-- decide an order bumps updated_at, so stuck orders rotate to the back instead of starving the batch.
CREATE INDEX orders_saga_queue ON orders (status, updated_at) WHERE status IN ('PAYMENT_PENDING', 'REFUNDING');
-- Replaced by the index above (the jobs order by updated_at, not created_at).
DROP INDEX orders_pending_by_age;
