#!/bin/sh
# pg-main: one schema + one login role per service (ADR 0001, D1). Inventory has its own instance.
# Passwords come from the environment (.env on the VM; local defaults = role name).
set -eu
psql -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB" \
  -v catalog_pw="${CATALOG_DB_PASSWORD:-catalog}" \
  -v checkout_pw="${CHECKOUT_DB_PASSWORD:-checkout}" \
  -v notification_pw="${NOTIFICATION_DB_PASSWORD:-notification}" <<'SQL'
CREATE ROLE catalog      LOGIN PASSWORD :'catalog_pw';
CREATE ROLE checkout     LOGIN PASSWORD :'checkout_pw';
CREATE ROLE notification LOGIN PASSWORD :'notification_pw';
CREATE SCHEMA catalog      AUTHORIZATION catalog;
CREATE SCHEMA checkout     AUTHORIZATION checkout;
CREATE SCHEMA notification AUTHORIZATION notification;
ALTER ROLE catalog      SET search_path = catalog;
ALTER ROLE checkout     SET search_path = checkout;
ALTER ROLE notification SET search_path = notification;
REVOKE CREATE ON SCHEMA public FROM PUBLIC;
REVOKE ALL ON DATABASE blinkut FROM PUBLIC;
GRANT CONNECT ON DATABASE blinkut TO catalog, checkout, notification;
SQL
