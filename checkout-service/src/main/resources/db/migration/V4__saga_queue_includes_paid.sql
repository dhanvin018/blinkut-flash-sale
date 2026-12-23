-- Saga timers (Claude, build mode, 2026-12-24; DECISIONS #81-#82). The PAID re-emit job scans PAID by
-- updated_at too, so the partial job-queue index now covers it. V3 is not edited (append-only migrations).
CREATE INDEX orders_saga_queue_v2 ON orders (status, updated_at)
    WHERE status IN ('PAYMENT_PENDING', 'PAID', 'REFUNDING');
DROP INDEX orders_saga_queue;
