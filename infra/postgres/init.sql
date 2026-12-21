-- pg-main: one database, one schema + one login role per service (ADR 0001, D1).
-- Inventory is NOT here: it has its own instance (pg-inventory, see init-inventory.sql).
-- Local-dev passwords only; the deployment overrides them from .env.
DO $$
DECLARE s TEXT;
BEGIN
  FOREACH s IN ARRAY ARRAY['catalog','checkout','notification'] LOOP
    EXECUTE format('CREATE ROLE %I LOGIN PASSWORD %L', s, s);
    EXECUTE format('CREATE SCHEMA %I AUTHORIZATION %I', s, s);
    EXECUTE format('ALTER ROLE %I SET search_path = %I', s, s);
  END LOOP;
END $$;
REVOKE CREATE ON SCHEMA public FROM PUBLIC;
REVOKE ALL ON DATABASE blinkut FROM PUBLIC;
GRANT CONNECT ON DATABASE blinkut TO catalog, checkout, notification;
