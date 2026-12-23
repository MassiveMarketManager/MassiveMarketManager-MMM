# Local setup of the backend

The first steps are in the [quick start](../../README.md#quick-start).

## Only through Compose

The backend runs only through Compose. PostgreSQL and Vault publish no ports on the host, and the backend reaches Vault as `vault:8200` in the Compose network. Starting it with `./mvnw spring-boot:run` or from the IDE is not supported.

The API is bound to `127.0.0.1` only.

## Open the database

The database is not published on the host. Use the following command, which asks for `POSTGRES_PASSWORD`:

```bash
docker exec -it mmm_postgres psql -U <POSTGRES_USER> -d <POSTGRES_DB>
```

## Roles

- The application connects as `DB_APP_USER`. This role can only work with data and cannot change the schema.
- The `migrate` service connects as `DB_OWNER_USER`.
- The superuser `POSTGRES_USER` cannot log in over the network.

The roles are created by `backend/ops/db/init`, and only when the data volume is empty.

## Migrations

The schema is created and changed only by the Flyway migrations in `backend/src/main/resources/db/migration`. The `migrate` service applies them and exits before the backend starts. If a migration fails, the backend is not started, and `docker compose logs migrate` shows why. Hibernate only checks that the schema fits.

## Recreate an old local database

A local database from before the separate roles or before Flyway has neither the roles nor the right table owner, so the backend cannot log in to it. It cannot be upgraded and has to be created again:

1. Add the `DB_OWNER_*` and `DB_APP_*` variables from `backend/env.example` to `backend/.env`.
2. Run `docker compose --profile dev down -v` once in `backend`. This deletes the local data.
3. Start the backend again as described in the quick start.
