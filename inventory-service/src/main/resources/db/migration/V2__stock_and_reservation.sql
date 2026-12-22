-- ADR 0002: stock and reservations. Written by Claude at Dhanvin's request (2026-12-22), reviewed by Dhanvin.
-- Flyway rule: never edit this file once it has run on the VM; add V3 instead.

-- §1 Stock per (store, product). `available` is a STORED column, changed only by guarded updates
-- (reserve: available >= :qty; release: only after HELD -> RELEASED changed a row).
-- IDs are TEXT because the eval hook sends them as given; TEXT accepts both "42" and "store-42".
CREATE TABLE stock (
    store_id    TEXT        NOT NULL,
    product_id  TEXT        NOT NULL,
    available   INTEGER     NOT NULL,
    version     BIGINT      NOT NULL DEFAULT 0,   -- for events (ADR 0004), not a concurrency guard
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (store_id, product_id),
    -- Backstop: if any code path is ever wrong, the database refuses the write instead of overselling.
    CONSTRAINT stock_available_non_negative CHECK (available >= 0)
);

-- §1, §4 Reservations. Two transitions only: HELD -> CONFIRMED, HELD -> RELEASED (with a reason).
CREATE TABLE reservation (
    id              UUID        PRIMARY KEY,
    user_id         TEXT        NOT NULL,
    store_id        TEXT        NOT NULL,
    product_id      TEXT        NOT NULL,
    qty             INTEGER     NOT NULL,
    status          TEXT        NOT NULL,
    release_reason  TEXT,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at      TIMESTAMPTZ NOT NULL,
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT reservation_qty_positive CHECK (qty > 0),
    CONSTRAINT reservation_status_valid CHECK (status IN ('HELD', 'CONFIRMED', 'RELEASED')),
    CONSTRAINT reservation_reason_valid CHECK (release_reason IN ('EXPIRED', 'CANCELLED', 'PAYMENT_FAILED')),
    -- A reason exists exactly when the reservation was released.
    CONSTRAINT reservation_reason_iff_released CHECK ((status = 'RELEASED') = (release_reason IS NOT NULL)),
    CONSTRAINT reservation_expiry_after_creation CHECK (expires_at > created_at)
);
-- No foreign key to stock, on purpose: every reservation INSERT happens in the same transaction as a
-- successful guarded UPDATE of its stock row, so the row always exists; an FK would add a KEY SHARE
-- lock check on the hot row for every reserve, for no extra safety.

-- §7 At most one HELD reservation per user and item: a retried reserve finds the existing one
-- instead of taking stock again. Partial, so CONFIRMED/RELEASED history doesn't block a new hold.
CREATE UNIQUE INDEX reservation_one_hold_per_user_item
    ON reservation (user_id, store_id, product_id)
    WHERE status = 'HELD';

-- §5 The TTL sweeper runs `WHERE status = 'HELD' AND expires_at < now() ORDER BY expires_at`
-- every few seconds. Partial, so the index only holds live holds and stays small as history grows.
CREATE INDEX reservation_held_by_expiry
    ON reservation (expires_at)
    WHERE status = 'HELD';
