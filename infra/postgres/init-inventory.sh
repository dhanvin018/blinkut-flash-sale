#!/bin/sh
# pg-inventory: dedicated instance for the hot-row service (ADR 0001, D1).
set -eu
psql -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB" \
  -v inventory_pw="${INVENTORY_DB_PASSWORD:-inventory}" <<'SQL'
CREATE ROLE inventory LOGIN PASSWORD :'inventory_pw';
CREATE SCHEMA inventory AUTHORIZATION inventory;
ALTER ROLE inventory SET search_path = inventory;
REVOKE CREATE ON SCHEMA public FROM PUBLIC;
REVOKE ALL ON DATABASE inventory FROM PUBLIC;
GRANT CONNECT ON DATABASE inventory TO inventory;
SQL
