# Base images are pinned by digest; Dependabot updates tag and digest together.

# ------------ Build stage ------------
FROM maven:3.9.16-eclipse-temurin-25@sha256:93b8a14ea2f412782e4e842651273b4d903e35cc496284f178fbbe2d67d00976 AS build
WORKDIR /app

# Caching dependencies
COPY pom.xml .
RUN --mount=type=cache,target=/root/.m2 mvn -B -q -DskipTests dependency:go-offline

# Build
COPY src ./src
RUN --mount=type=cache,target=/root/.m2 mvn -B -DskipTests clean package

# app.jar with only our classes, and the libraries next to it in lib. With one jar inside the other,
# virtual threads that load classes at the same time block each other more easily (#318).
RUN cp target/*.jar app.jar && java -Djarmode=tools -jar app.jar extract --destination extracted

# ------------ Migration stage ------------
# Flyway CLI (open source edition) with the SQL migrations baked in, so they are released and
# deployed by digest together with the application. Runs once before the application starts.
FROM flyway/flyway:13.14.0-alpine@sha256:459c9b7dd3dbeb2750c96143117ecaec28960e61ec775d07b8c63744eba59393 AS migrate
COPY src/main/resources/db/migration /flyway/sql
# No core dumps, as in the runtime stage: the environment holds the owner password. Read by the JVM
# itself, so JAVA_ARGS of the flyway script stays free.
ENV JAVA_TOOL_OPTIONS="-XX:-CreateCoredumpOnCrash"
# Security updates of the installed packages, which the base image gets only later. CI never takes this step
# from a cache (ops/release/build-images.sh). diff: the build stops if a package was added or removed.
RUN grep '^P:' /lib/apk/db/installed | sort > /tmp/before && apk upgrade --no-cache \
    && grep '^P:' /lib/apk/db/installed | sort | diff /tmp/before - && rm /tmp/before
# Drivers for Google Cloud: not used here, and with known vulnerabilities. (Flyway does not start without some of the
# other unused drivers.)
RUN rm -r /flyway/drivers/gcp
# The base image runs as root
USER 65534:65534

# ------------ Runtime stage ------------
FROM eclipse-temurin:25-jre@sha256:daac5882d913911e9e6a8636545b89fa774963a97a2f18f57825d288246ff15a AS runtime
LABEL org.opencontainers.image.title="MassiveMarketManager" \
      org.opencontainers.image.description="Spring Boot backend for MassiveMarketManager" \
      org.opencontainers.image.source="https://github.com/MassiveMarketManager/MassiveMarketManager-MMM" \
      org.opencontainers.image.vendor="MassiveMarketManager"

# Security updates, as in the migration stage. apt-get upgrade never adds or removes a package. Without
# --error-on a server that does not answer would be no error, and the old packages would stay.
RUN apt-get update --error-on=any && DEBIAN_FRONTEND=noninteractive apt-get upgrade --yes \
    && apt-get clean && rm -rf /var/lib/apt/lists/*
# A service manager of the base image: not used here, and with known vulnerabilities
RUN rm /usr/bin/pebble

# Non-root user
RUN addgroup --system app && adduser --system --ingroup app app
# Before USER: the folder belongs to root, so the application cannot change its own files.
WORKDIR /opt/app
USER app

COPY --from=build /app/extracted/lib/ /opt/app/lib/
COPY --from=build /app/extracted/app.jar /opt/app/app.jar

# Container-aware JVM defaults. Half of the container's memory for the heap: password hashing
# (Argon2id) allocates so much that the heap really grows to its maximum, and the JVM needs a few
# hundred MB besides it. With 75% of 1 GB the kernel killed the container under load.
# G1 is set explicitly: on small machines the JVM would pick the serial collector, whose pauses were
# at least twice as long under hashing load (195 ms instead of 89 ms).
# glibc keeps freed memory in up to eight pools per core; the JVM does not see it, the container's limit
# does. Two pools leave about 40 MB more room under repeated load.
ENV MALLOC_ARENA_MAX=2
# No core dump when the JVM crashes: it would contain passwords and keys. The core limit of 0 in
# compose.yaml is not enough: it does not apply when the kernel pipes the dump to a program.
# maxPoolSize: the most carrier threads for virtual threads; the default of 256 is the whole pids_limit in
# compose.yaml. Normally there is one per CPU. Do not set more here (parallelism): requests would then take
# the CPU from the password hashing. HangWatchdog adds some during a hang (#318).
ENV JAVA_TOOL_OPTIONS="-XX:-CreateCoredumpOnCrash -XX:+ExitOnOutOfMemoryError -XX:+UseG1GC -XX:MaxRAMPercentage=50.0 -XX:InitialRAMPercentage=25.0 -Djdk.virtualThreadScheduler.maxPoolSize=128 -Dfile.encoding=UTF-8 -Duser.timezone=UTC"

# This image knows the invitation command: ops/invitations.sh refuses images without the label, which
# would ignore the command and try to start the web application.
LABEL com.massivemarketmanager.invitations="1"

EXPOSE 9000
ENTRYPOINT ["java","-jar","/opt/app/app.jar"]

# ------------ Page stages, only for a release ------------
# The frontend is not in this folder. Whoever builds a release passes its folder:
#   docker build --target release --build-context frontend=../frontend .
# Without it this empty stage is used, and the build of a release fails.
FROM scratch AS frontend

FROM node:26-alpine@sha256:5f34ae846dc28d3666d2929d94301a3cf79ca946c36f467525ee869dfb171e33 AS page
WORKDIR /page
# Single files and folders only: no .env, no node_modules, no older build
COPY --from=frontend package.json package-lock.json .nvmrc ./
RUN test "$(node -p 'process.versions.node.split(".")[0]')" = "$(tr -d 'v\r\n' < .nvmrc)"
RUN npm ci --ignore-scripts --no-audit --no-fund
COPY --from=frontend index.html vite.config.js jsconfig.json ./
COPY --from=frontend public ./public
COPY --from=frontend src ./src
RUN npm run build

FROM build AS app-with-page
COPY --from=page /page/dist /app/page/static
RUN jar --update --file extracted/app.jar -C page static

# ------------ Release stage ------------
# The runtime stage with the page inside app.jar. This is the image that is published and deployed.
FROM runtime AS release
COPY --from=app-with-page /app/extracted/app.jar /opt/app/app.jar
