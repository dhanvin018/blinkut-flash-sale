-- The provider's own record of every payment. It must survive a restart (O7): checkout asks about a payment
-- minutes or days later (reconcile, refund), and "never heard of it" leaves the customer's money stuck.
CREATE TABLE payments (
    payment_id     text        PRIMARY KEY,
    order_id       text        NOT NULL UNIQUE, -- the idempotency key: one order, one charge
    amount         bigint      NOT NULL CHECK (amount > 0),
    status         text        NOT NULL DEFAULT 'PENDING'
                   CHECK (status IN ('PENDING', 'SUCCEEDED', 'FAILED', 'CANCELLED', 'REFUNDED')),
    settle_at      timestamptz NOT NULL,        -- when the outcome is drawn
    correlation_id text,                        -- of the checkout request; the webhook carries it back
    created_at     timestamptz NOT NULL
);

-- The settle job's queue: only the payments still waiting for an outcome.
CREATE INDEX payments_due ON payments (settle_at) WHERE status = 'PENDING';
