-- Consumer dedupe (ADR 0004): inserted in the same transaction as the effect of an event.
CREATE TABLE processed_events (
    event_id     UUID        PRIMARY KEY,
    consumer     TEXT        NOT NULL,
    processed_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
