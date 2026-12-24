# Local setup of the backend

The first steps are in the [quick start](../../README.md#quick-start).

## Only through Compose

The backend runs only through Compose. PostgreSQL publishes no port on the host. Starting the backend with `./mvnw spring-boot:run` or from the IDE is not supported.

The API is bound to `127.0.0.1` only.

## Open the database

The database is not published on the host. Use the following command, which asks for `POSTGRES_PASSWORD`:

```bash
docker exec -it mmm_postgres psql -U <POSTGRES_USER> -d <POSTGRES_DB>
```

The command runs as the user `postgres`. The file system is read-only, so `psql` cannot save its history.

## Dump and restore

A dump goes through standard output and input: `/tmp` in the container is small, and `docker cp` into a read-only container does not work. The examples are for bash, because `>` in Windows PowerShell 5.1 damages binary output.

```bash
(umask 077 && docker exec mmm_postgres sh -c 'PGPASSWORD="$POSTGRES_PASSWORD" pg_dump -Fc -U "$POSTGRES_USER" "$POSTGRES_DB"' > ~/mmm.dump)
```

The file contains personal data and password hashes. With `umask 077` other users of the computer cannot read it. Keep it outside the repository and delete it when you no longer need it.

Before you restore:

- Restore only dumps you made yourself. The restore runs as the superuser, so a manipulated dump can execute anything in the database container.
- The dump must come from the same schema version. `--clean` removes only what is in the dump: an older dump leaves newer tables behind, and `migrate` then fails. Restore an older dump into a new, empty database, before `migrate` runs.
- Stop the backend.

This replaces the data in the database:

```bash
docker exec -i mmm_postgres sh -c 'PGPASSWORD="$POSTGRES_PASSWORD" pg_restore --clean --if-exists --single-transaction -U "$POSTGRES_USER" -d "$POSTGRES_DB"' < ~/mmm.dump
```

## Rights of the containers

Every container runs without root and without Linux capabilities, on a read-only file system and with a limit for processes. All except Mailpit also have a memory limit. Only `/tmp` and `/dev/shm` can be written, and for PostgreSQL also its data volume and `/run/postgresql`. `/tmp` is in memory: its content is gone when the container stops, including the mail in Mailpit.

If the JVM crashes, its report (`hs_err_pid*.log`) is in `/tmp` and gone after a restart. That is on purpose, because it can contain parts of the memory.

`ComposeFileTest` checks these settings for every service, also for new ones. It also refuses a second Compose file in `backend`, such as `compose.override.yaml`, because Compose would load it without being asked.

If a container hits its memory limit, the kernel kills a process in it. For PostgreSQL there are two cases:

- The kernel kills one of the other processes: PostgreSQL logs `terminated by signal 9`, restarts its processes, and the container keeps running.
- The kernel kills the main process: the container ends with exit code 137 and Docker starts it again.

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
