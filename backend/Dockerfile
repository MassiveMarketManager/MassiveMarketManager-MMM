# ------------ Build stage ------------
FROM maven:3.10.2-eclipse-temurin-27 AS build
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
# Kept before the runtime stage: a build without --target must still produce the application.
FROM flyway/flyway:13.14.0-alpine@sha256:459c9b7dd3dbeb2750c96143117ecaec28960e61ec775d07b8c63744eba59393 AS migrate
COPY src/main/resources/db/migration /flyway/sql
# No core dumps, as in the runtime stage: the environment holds the owner password. Read by the JVM
# itself, so JAVA_ARGS of the flyway script stays free.
ENV JAVA_TOOL_OPTIONS="-XX:-CreateCoredumpOnCrash"
# The base image runs as root
USER 65534:65534

# ------------ Runtime stage ------------
FROM eclipse-temurin:25-jre AS runtime
LABEL org.opencontainers.image.title="MassiveMarketManager" \
      org.opencontainers.image.description="Spring Boot backend for MassiveMarketManager" \
      org.opencontainers.image.source="https://example.com/your-repo" \
      org.opencontainers.image.vendor="MassiveMarketManager"

# Non-root user
RUN addgroup --system app && adduser --system --ingroup app app
USER app

WORKDIR /opt/app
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
