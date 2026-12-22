-- ADR 0003: orders (the saga's state), idempotency keys, received payment webhooks.
-- Written by Claude (build mode, 2026-12-23). Flyway rule: never edit after it ran on the VM; add V3.

-- The order row IS the saga state. Every status change is a guarded UPDATE ... WHERE status = :expected.
CREATE TABLE orders (
    id              UUID        PRIMARY KEY,
    user_id         TEXT        NOT NULL,
    -- One order per reservation (ADR 0003 D1): a second checkout of the same reservation with another
    -- Idempotency-Key gets the existing order back instead of a second order and a second charge.
    reservation_id  UUID        NOT NULL UNIQUE,
    store_id        TEXT        NOT NULL,
    product_id      TEXT        NOT NULL,
    qty             INTEGER     NOT NULL,
    amount          BIGINT      NOT NULL,          -- minor units (paise)
    status          TEXT        NOT NULL,
    payment_id      TEXT,                          -- null until the provider accepted the payment
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT orders_qty_positive CHECK (qty > 0),
    CONSTRAINT orders_amount_positive CHECK (amount > 0),
    CONSTRAINT orders_status_valid CHECK (status IN
        ('PAYMENT_PENDING', 'PAID', 'CONFIRMED', 'FAILED', 'EXPIRED', 'REFUNDING', 'CANCELLED'))
);
-- The payment-timeout job (saga) scans only pending orders, oldest first.
CREATE INDEX orders_pending_by_age ON orders (created_at) WHERE status = 'PAYMENT_PENDING';

-- POST /api/checkout idempotency (ADR 0003 step 1). Keys are per user: two users may pick the same key.
-- IN_PROGRESS is a lease: a crashed request's key can be taken over after a timeout instead of
-- answering 409 forever.
CREATE TABLE idempotency_keys (
    user_id          TEXT        NOT NULL,
    idem_key         TEXT        NOT NULL,
    request_hash     TEXT        NOT NULL,        -- same key + different request → 422
    state            TEXT        NOT NULL,
    response_status  INTEGER,
    response_body    TEXT,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (user_id, idem_key),
    CONSTRAINT idem_state_valid CHECK (state IN ('IN_PROGRESS', 'COMPLETED')),
    CONSTRAINT idem_response_iff_completed CHECK ((state = 'COMPLETED') = (response_status IS NOT NULL))
);

-- Every verified payment webhook, once (dedupe on event_id, ADR 0003 step 2). This is an inbox: the
-- webhook stores the event and answers 2xx; the saga applies it and sets processed_at.
CREATE TABLE payment_events (
    event_id      TEXT        PRIMARY KEY,
    order_id      UUID        NOT NULL REFERENCES orders (id),
    outcome       TEXT        NOT NULL,
    payment_id    TEXT,
    raw_body      TEXT        NOT NULL,
    received_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    processed_at  TIMESTAMPTZ,
    CONSTRAINT payment_events_outcome_valid CHECK (outcome IN ('SUCCEEDED', 'FAILED'))
);
CREATE INDEX payment_events_unprocessed ON payment_events (received_at) WHERE processed_at IS NULL;
