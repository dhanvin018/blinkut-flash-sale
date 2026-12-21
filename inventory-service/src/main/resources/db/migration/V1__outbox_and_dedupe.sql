-- Infrastructure tables (ADR 0004). Business tables come in later migrations.

-- Outbox: written in the same transaction as the business change; a relay publishes it.
CREATE TABLE outbox (
    id           BIGSERIAL PRIMARY KEY,           -- publish order
    event_id     UUID        NOT NULL UNIQUE,
    topic        TEXT        NOT NULL,
    msg_key      TEXT        NOT NULL,            -- partition key (ordering)
    event_type   TEXT        NOT NULL,
    payload      JSONB       NOT NULL,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    published_at TIMESTAMPTZ
);
CREATE INDEX outbox_unpublished ON outbox (id) WHERE published_at IS NULL;

-- Consumer dedupe: inserted in the same transaction as the effect of an event.
CREATE TABLE processed_events (
    event_id     UUID        PRIMARY KEY,
    consumer     TEXT        NOT NULL,
    processed_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
