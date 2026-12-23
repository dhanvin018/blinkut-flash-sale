-- Catalog read model (CQRS, ADR 0004, DECISIONS #90): a copy of inventory's stock, fed by stock events.
-- Never written by a customer request. `version` is inventory's stock.version: an event is applied only
-- if it is newer, so duplicates, redeliveries and replays are harmless (idempotent by version).
CREATE TABLE product_stock (
    store_id     TEXT        NOT NULL,
    product_id   TEXT        NOT NULL,
    available    INTEGER     NOT NULL,
    version      BIGINT      NOT NULL,
    event_at     TIMESTAMPTZ NOT NULL,   -- when inventory made the change (event occurred_at)
    updated_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (store_id, product_id)
);
