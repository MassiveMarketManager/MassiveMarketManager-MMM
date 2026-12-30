#!/bin/sh
# Runs once, when the PostgreSQL data directory is initialized (docker-entrypoint-initdb.d).
#
# Roles:
#   POSTGRES_USER   bootstrap superuser of the image; only for initialization and manual
#                   administration through docker exec. pg_hba.conf rejects it over the network.
#   DB_OWNER_USER   owns schema public; used only by Flyway to run migrations.
#   DB_APP_USER     used by the application; data access only (SELECT, INSERT, UPDATE, DELETE).
# Neither DB_OWNER_USER nor DB_APP_USER is a superuser or may create databases or roles, replicate,
# bypass row security, run server programs or read and write server files.
set -eu

# After a failure Docker starts the container again, but the image finds a database and skips this
# script: nothing repairs the volume, and only the healthcheck keeps it from being used. If the image
# sources this file (it does so when the file is not executable), exit ends the entrypoint, too.
fail() {
  echo "01-roles.sh: $1. The database volume is INCOMPLETE, correcting .env alone does not repair it: see \"Roles\" in docs/backend/local_setup.md" >&2
  exit 1
}

[ -n "${DB_OWNER_USER:-}" ] && [ -n "${DB_OWNER_PASSWORD:-}" ] \
  && [ -n "${DB_APP_USER:-}" ] && [ -n "${DB_APP_PASSWORD:-}" ] \
  || fail "DB_OWNER_USER, DB_OWNER_PASSWORD, DB_APP_USER and DB_APP_PASSWORD must be set"

if [ "$POSTGRES_USER" = "$DB_OWNER_USER" ] || [ "$POSTGRES_USER" = "$DB_APP_USER" ] \
  || [ "$DB_OWNER_USER" = "$DB_APP_USER" ]; then
  fail "POSTGRES_USER, DB_OWNER_USER and DB_APP_USER must be three different names"
fi

# One transaction: the roles exist only if everything succeeded. No password as an argument: every user
# of the host can read those. VERBOSITY: otherwise psql can quote the line of a failed statement.
psql --set=ON_ERROR_STOP=1 --set=VERBOSITY=terse --no-psqlrc --single-transaction --file=- \
  --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" <<'SQL' || fail "a statement failed, see the ERROR above"
-- Otherwise the server logs a failed statement in full, with the password.
SET log_min_error_statement = panic;

\getenv db POSTGRES_DB
\getenv owner DB_OWNER_USER
\getenv owner_pw DB_OWNER_PASSWORD
\getenv app DB_APP_USER
\getenv app_pw DB_APP_PASSWORD

-- Network logins are allowed only for members of this group (see pg_hba.conf).
CREATE ROLE mmm_network_login NOLOGIN;

CREATE ROLE :"owner" LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS
  PASSWORD :'owner_pw' IN ROLE mmm_network_login;
CREATE ROLE :"app" LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS
  PASSWORD :'app_pw' IN ROLE mmm_network_login;

-- Nobody but these two roles may connect to the application database, and nobody may connect to
-- the other databases (the superuser is not affected by these privileges).
REVOKE ALL ON DATABASE :"db" FROM PUBLIC;
REVOKE ALL ON DATABASE postgres FROM PUBLIC;
REVOKE ALL ON DATABASE template1 FROM PUBLIC;
GRANT CONNECT ON DATABASE :"db" TO :"owner", :"app";

-- Only the owner creates objects in public; the application may only use them.
REVOKE ALL ON SCHEMA public FROM PUBLIC;
ALTER SCHEMA public OWNER TO :"owner";
GRANT USAGE ON SCHEMA public TO :"app";

-- Everything the owner creates later (by Flyway migrations) is usable by the application,
-- with data privileges only.
ALTER DEFAULT PRIVILEGES FOR ROLE :"owner" IN SCHEMA public
  GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO :"app";
ALTER DEFAULT PRIVILEGES FOR ROLE :"owner" IN SCHEMA public
  GRANT USAGE, SELECT ON SEQUENCES TO :"app";
SQL
