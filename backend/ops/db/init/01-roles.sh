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

: "${DB_OWNER_USER:?}" "${DB_OWNER_PASSWORD:?}" "${DB_APP_USER:?}" "${DB_APP_PASSWORD:?}"

psql -v ON_ERROR_STOP=1 --no-psqlrc --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" \
  --set=db="$POSTGRES_DB" \
  --set=owner="$DB_OWNER_USER" --set=owner_pw="$DB_OWNER_PASSWORD" \
  --set=app="$DB_APP_USER" --set=app_pw="$DB_APP_PASSWORD" <<'SQL'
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
