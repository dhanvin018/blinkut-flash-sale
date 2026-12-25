-- ADR 0006: fulfil from the nearest store that has stock.

CREATE TABLE store_location (
    store_id    TEXT             PRIMARY KEY,
    lat         DOUBLE PRECISION NOT NULL CHECK (lat BETWEEN -90 AND 90),
    lng         DOUBLE PRECISION NOT NULL CHECK (lng BETWEEN -180 AND 180),
    updated_at  TIMESTAMPTZ      NOT NULL DEFAULT now()
);

-- Which stores carry this product. `available` is left out on purpose: indexing it would stop HOT
-- updates, so every reserve on the hot row would also have to write an index entry.
CREATE INDEX stock_by_product ON stock (product_id);

ALTER TABLE reservation ADD COLUMN nearest BOOLEAN NOT NULL DEFAULT false;

-- A nearest search tries several stores, so the per-store index can't stop a retry from holding a
-- second unit at another store. This one can (ADR 0006 §4).
CREATE UNIQUE INDEX reservation_one_nearest_hold_per_user_product
    ON reservation (user_id, product_id)
    WHERE status = 'HELD' AND nearest;
