-- pg-inventory: dedicated instance for the hot-row service (ADR 0001, D1).
CREATE ROLE inventory LOGIN PASSWORD 'inventory';
CREATE SCHEMA inventory AUTHORIZATION inventory;
ALTER ROLE inventory SET search_path = inventory;
REVOKE CREATE ON SCHEMA public FROM PUBLIC;
REVOKE ALL ON DATABASE inventory FROM PUBLIC;
GRANT CONNECT ON DATABASE inventory TO inventory;
