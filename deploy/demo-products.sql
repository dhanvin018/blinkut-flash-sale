-- Demo products: 8 grocery items in 3 Bengaluru dark stores, so the live product list has something to show.
-- Run it again any time to put the demo stock back to the levels below.
--
--   Local:  docker compose exec -T postgres-inventory psql -v ON_ERROR_STOP=1 -U postgres -d inventory < deploy/demo-products.sql
--   VM:     docker compose -f docker-compose.yml -f deploy/docker-compose.prod.yml exec -T postgres-inventory \
--             psql -v ON_ERROR_STOP=1 -U postgres -d inventory < deploy/demo-products.sql
--   See it: GET /api/stores/demo/products (also demo-indiranagar, demo-hsr)
--
-- Runs on INVENTORY's database, the source of truth, never on the catalog's copy. Stock and its StockSet event
-- are written in ONE transaction (outbox, ADR 0004): both happen or neither. The relay then publishes the
-- events and the catalog updates itself within about a second. Without the event the item could be reserved
-- but would never appear in the product list.
--
-- Same steps as StockAdmin.seed (the eval hook), for many items at once. Touches only the stores listed here.
-- A reset cancels open holds on these items: don't run it while someone is demoing a checkout.
BEGIN;
SET LOCAL search_path = inventory;

CREATE TEMP TABLE demo_store (store_id text PRIMARY KEY, lat float8, lng float8) ON COMMIT DROP;
INSERT INTO demo_store VALUES
    ('demo',             12.9352, 77.6245),   -- Koramangala
    ('demo-indiranagar', 12.9719, 77.6412),
    ('demo-hsr',         12.9116, 77.6389);

-- One row per product, one column per store. There is no product-name table: the id is what people see.
CREATE TEMP TABLE demo_stock ON COMMIT DROP AS
SELECT s.store_id, p.product_id, s.available
  FROM (VALUES
    --  product                demo  indiranagar  hsr
    ('milk-500ml',              120,          80,  60),
    ('bread-400g',               60,          40,  30),
    ('eggs-12',                  50,          35,  25),
    ('basmati-rice-1kg',         40,          30,  20),
    ('dark-chocolate-100g',      75,          50,  40),
    ('kaju-katli-500g',          25,          15,  10),
    ('led-string-lights-10m',     3,          20,  15),   -- almost gone at demo
    ('diya-set-12',               0,           8,   5)    -- sold out at demo: try /api/cart/reserve-nearest
  ) AS p (product_id, demo, indiranagar, hsr)
  CROSS JOIN LATERAL (VALUES
    ('demo', p.demo), ('demo-indiranagar', p.indiranagar), ('demo-hsr', p.hsr)
  ) AS s (store_id, available);

INSERT INTO store_location (store_id, lat, lng)
SELECT store_id, lat, lng FROM demo_store ORDER BY store_id
ON CONFLICT (store_id) DO UPDATE SET lat = EXCLUDED.lat, lng = EXCLUDED.lng, updated_at = now();

-- 1. Stock first: this takes each row's lock, so any reserve that got there earlier has committed.
--    Sorted, so two runs at once lock rows in the same order and can't deadlock.
INSERT INTO stock (store_id, product_id, available, version)
SELECT store_id, product_id, available, 0 FROM demo_stock ORDER BY store_id, product_id
ON CONFLICT (store_id, product_id) DO UPDATE
   SET available = EXCLUDED.available, version = stock.version + 1, updated_at = now();

-- 2. Then open holds, in a separate statement so it sees those commits. Their units are NOT given back:
--    the new level already counts them, and a later expiry would add phantom stock on top (oversell).
UPDATE reservation r
   SET status = 'RELEASED', release_reason = 'CANCELLED', updated_at = now()
  FROM demo_stock d
 WHERE r.store_id = d.store_id AND r.product_id = d.product_id AND r.status = 'HELD';

-- 3. One StockSet event per item (docs/events/StockSet.schema.json), carrying the level and version just written.
INSERT INTO outbox (event_id, topic, msg_key, event_type, payload)
SELECT e.id, 'inventory.events', e.item, 'StockSet',
       jsonb_build_object(
           'event_id',       e.id,
           'event_type',     'StockSet',
           'event_version',  1,
           'occurred_at',    to_char(clock_timestamp() AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"'),
           'aggregate_id',   e.item,
           'correlation_id', 'demo-products',
           'store_id',       e.store_id,
           'product_id',     e.product_id,
           'available',      e.available,
           'version',        e.version)
  FROM (SELECT gen_random_uuid() AS id, s.store_id || ':' || s.product_id AS item,
               s.store_id, s.product_id, s.available, s.version
          FROM stock s JOIN demo_stock d USING (store_id, product_id)
         ORDER BY s.store_id, s.product_id) e;

SELECT s.store_id, s.product_id, s.available, s.version
  FROM stock s JOIN demo_stock d USING (store_id, product_id)
 ORDER BY s.store_id, s.product_id;
COMMIT;
