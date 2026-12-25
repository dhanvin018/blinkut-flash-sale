#!/bin/sh
# pg-main: one schema + one login role per service (ADR 0001, D1). Inventory has its own instance.
# Passwords come from the environment (.env on the VM; local defaults = role name).
# Runs on an empty volume, and again on every deploy (remote-deploy.sh), so a service added later gets its
# schema too. Safe to repeat: it only creates what is missing and never changes an existing password.
set -eu
psql -q -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB" \
  -v catalog_pw="${CATALOG_DB_PASSWORD:-catalog}" \
  -v checkout_pw="${CHECKOUT_DB_PASSWORD:-checkout}" \
  -v notification_pw="${NOTIFICATION_DB_PASSWORD:-notification}" \
  -v payment_pw="${PAYMENT_DB_PASSWORD:-payment}" <<'SQL'
SELECT format('CREATE ROLE %I LOGIN PASSWORD %L', r.name, r.pw)
  FROM (VALUES ('catalog', :'catalog_pw'), ('checkout', :'checkout_pw'),
               ('notification', :'notification_pw'), ('payment', :'payment_pw')) AS r(name, pw)
 WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = r.name)
\gexec
SET client_min_messages = warning;
CREATE SCHEMA IF NOT EXISTS catalog      AUTHORIZATION catalog;
CREATE SCHEMA IF NOT EXISTS checkout     AUTHORIZATION checkout;
CREATE SCHEMA IF NOT EXISTS notification AUTHORIZATION notification;
CREATE SCHEMA IF NOT EXISTS payment      AUTHORIZATION payment;
ALTER ROLE catalog      SET search_path = catalog;
ALTER ROLE checkout     SET search_path = checkout;
ALTER ROLE notification SET search_path = notification;
ALTER ROLE payment      SET search_path = payment;
REVOKE CREATE ON SCHEMA public FROM PUBLIC;
REVOKE ALL ON DATABASE blinkut FROM PUBLIC;
GRANT CONNECT ON DATABASE blinkut TO catalog, checkout, notification, payment;
SQL
