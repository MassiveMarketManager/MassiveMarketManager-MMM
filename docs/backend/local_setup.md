# Local setup of the backend

The first steps are in the [quick start](../../README.md#quick-start).

## Docker version

You need Docker Engine 29.10.2 or newer. Install newer security releases when they appear. This command shows the version of the server:

```bash
docker version --format '{{.Server.Version}}'
```

Docker Desktop has its own version number. What counts is the version of the server.

Do not use an older version:

- Before 28.0.0, computers in the same network segment could reach ports published on `127.0.0.1`, where Compose publishes the API and Mailpit. 28.3.3 fixed a similar error after a reload of firewalld (CVE-2025-54388).
- 28.5.2 fixed three errors in runc that allow a way out of a container (CVE-2025-31133, CVE-2025-52565, CVE-2025-52881).
- 29.10.2 contains further security fixes.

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

## Exit code 70 of the backend

The backend watches itself. During a hang its virtual threads make no progress and it answers no requests. It then adds threads. If that does not help, or if it is the third hang in a short time, it ends itself with exit code 70, so that Docker starts it again. In production Docker does that every time. It restarts `app-dev` at most five times; after that, start it yourself.

This is not a normal shutdown: requests that are still running are cut off, and the last counts of the [security events](security_events.md#counted-events) are lost.

The backend writes about this in lines that begin with `HangWatchdog: `, without the usual prefix of the log:

| Line | Meaning |
|---|---|
| `virtual threads make no progress. Carrier threads added.` | A hang has begun, and threads were added against it. |
| `virtual threads make no progress again. The added carrier threads are still there.` | The next hang has begun before the added threads were removed. |
| `virtual threads run again. The added carrier threads are removed.` | The hang is over. |
| `virtual threads still make no progress. The process ends itself with exit code 70, ...` | The hang could not be ended. |
| `virtual threads make no progress for the third time in a short time. The process ends itself with exit code 70, ...` | The hang comes back again and again. |
| `the rehearsal at the start was not completed. ...` | The backend runs and is watched, but the watchdog could not try out all its steps at the start. In a hang it could get stuck itself. |
| `an error of its own, it goes on: ...` | An error in the watchdog, which keeps watching. If the line comes at the start, it may be unable to add threads. Then it can only end the process. With `OutOfMemoryError` the application itself is affected too: it probably cannot start threads either. If that lasts, the backend ends itself with exit code 70. |

After a restart `docker ps` no longer shows the exit code, and Docker does not keep it for long. You can still see how often Docker has restarted the container and when it last started (`mmm_backend_dev` in dev):

```bash
docker inspect -f '{{.RestartCount}} {{.State.StartedAt}}' mmm_backend
```

The line about the end can be missing if the output is blocked, and so can the lines before it. Then the log only shows that the application starts again without having shut down normally. It looks the same after exit code 137.

What to do:

- If the hang is over or the backend runs again, nothing is urgent. But a hang is a mistake in the application, so report the lines with their times: `docker logs -t mmm_backend` (`mmm_backend_dev` in dev). Send them to the maintainers directly, not in a public issue. Send only the lines of the watchdog, because the rest of the log contains personal data.
- If it happens again and again, a restart does not solve it. Save the log before you update or remove the container, because Docker deletes it together with the container.
- After a line with `OutOfMemoryError`, whenever it comes, look at the memory and the number of processes (`PIDS`) with `docker stats --no-stream mmm_backend`. If the line comes again, restart the backend and report it in the same way.
- After a line about the rehearsal or another error at the start, restart the backend when it suits you. If the line comes again, report it in the same way.
- After another error later on, no restart is needed. Report the line in the same way.

## Roles

- The application connects as `DB_APP_USER`. This role can only work with data and cannot change the schema.
- The `migrate` service (`migrate-dev` in dev) connects as `DB_OWNER_USER`.
- The superuser `POSTGRES_USER` cannot log in over the network.

The roles are created by `backend/ops/db/init`, and only when the data volume is empty. `POSTGRES_USER`, `DB_OWNER_USER` and `DB_APP_USER` must be three different names.

If this first initialization fails, the volume stays incomplete: `mmm_postgres` becomes `unhealthy`, and neither `migrate` nor the backend starts. `docker logs mmm_postgres` then contains a line with `The database volume is INCOMPLETE`, and the reason stands above it or in the line itself. The line is missing if the initialization was interrupted, or if the container was created again since then, for example after a change of `backend/.env`. Correcting `backend/.env` alone does not help, because the initialization does not run a second time.

Create the volume again, but **only if the database is new and still empty, because this deletes all its data**:

1. Check that the database is empty. The names and the password are those the volume was created with:

   ```bash
   docker exec -it mmm_postgres psql -U <POSTGRES_USER> -d <POSTGRES_DB> -c "SELECT count(*) FROM pg_stat_user_tables"
   ```

   Go on only if the result is `0`. With any other number, or if the command fails, do not delete the volume.
2. Correct `backend/.env`.
3. Run `docker compose --profile dev down -v` in `backend` (in production `--profile prod`). This deletes the volume.
4. Start the backend again.

If the database already contains data, do not delete the volume. `mmm_postgres` is also `unhealthy` if `DB_APP_USER` or `DB_APP_PASSWORD` in `backend/.env` no longer matches the database: put the old value back.

## Migrations

The schema is created and changed only by the Flyway migrations in `backend/src/main/resources/db/migration`. The `migrate` service (`migrate-dev` in dev) applies them and exits before the backend starts. If a migration fails, the backend is not started, and `docker logs mmm_migrate` (`mmm_migrate_dev` in dev) shows why. Hibernate only checks that the schema fits.

## Recreate an old local database

A local database from before the separate roles or before Flyway has neither the roles nor the right table owner, so the backend cannot log in to it. It cannot be upgraded and has to be created again:

1. Add the `DB_OWNER_*` and `DB_APP_*` variables from `backend/env.example` to `backend/.env`.
2. Run `docker compose --profile dev down -v` once in `backend`. This deletes the local data.
3. Start the backend again as described in the quick start.
