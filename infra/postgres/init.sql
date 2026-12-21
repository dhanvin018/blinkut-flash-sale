-- One database, one schema + one login role per service (ADR 0001).
-- Local-dev passwords only; the deployment overrides them from .env.
DO $$
DECLARE s TEXT;
BEGIN
  FOREACH s IN ARRAY ARRAY['catalog','inventory','checkout','notification'] LOOP
    EXECUTE format('CREATE ROLE %I LOGIN PASSWORD %L', s, s);
    EXECUTE format('CREATE SCHEMA %I AUTHORIZATION %I', s, s);
    EXECUTE format('ALTER ROLE %I SET search_path = %I', s, s);
  END LOOP;
END $$;
REVOKE CREATE ON SCHEMA public FROM PUBLIC;
