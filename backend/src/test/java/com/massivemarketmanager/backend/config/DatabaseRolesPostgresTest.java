package com.massivemarketmanager.backend.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.awaitility.Awaitility.await;

import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.exception.DockerException;
import com.massivemarketmanager.backend.PostgresContainers;
import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.awaitility.core.ConditionFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/**
 * The first start of the database: ops/db/init/01-roles.sh, with the options and the healthcheck of
 * compose.yaml (#260). One container initializes normally, in the others the script fails halfway.
 */
class DatabaseRolesPostgresTest {

  private static final String SCRIPT = "/docker-entrypoint-initdb.d/01-roles.sh";

  private static final String OWNER = "mmm owner'\"\\$1%s";
  private static final String APP = "mmm app'\"\\$2%s";
  /** What to look for in logs: around it SQL would escape the special characters. */
  private static final String OWNER_SECRET = UUID.randomUUID().toString();
  private static final String APP_SECRET = UUID.randomUUID().toString();
  private static final String OWNER_PASSWORD = "o '\"\\$1%s" + OWNER_SECRET;
  private static final String APP_PASSWORD = "a '\"\\$2%s" + APP_SECRET;

  private static final Map<String, Object> COMPOSE = postgresOfCompose();
  private static final String HEALTHCHECK = healthcheck();

  /** Stops the initialization at this file until /tmp/go exists. */
  private static final Transferable GATE = Transferable.of("""
      #!/bin/sh
      touch /tmp/paused
      until [ -e /tmp/go ]; do sleep 0.2; done
      """, 0755);

  /** Not executable, as on a Linux server: the image sources the script. */
  private static final PostgreSQLContainer NORMAL = database(OWNER, APP, 0644)
      .withCopyToContainer(GATE, "/docker-entrypoint-initdb.d/02-gate.sh")
      // Prints its arguments instead of connecting; used only with /opt in front of the PATH.
      .withCopyToContainer(Transferable.of("#!/bin/sh\nprintf '%s\\n' \"$@\"\n", 0755), "/opt/psql");

  /** Where the script fails, and the error in the log. */
  enum Failure {
    /** The script itself creates a role with this name: the last CREATE ROLE, with a password, fails. */
    AT_THE_LAST_ROLE(failing("mmm_network_login"), "role \"mmm_network_login\" already exists"),

    /** Both roles are created and may connect, then REVOKE ALL ON SCHEMA public fails. */
    AFTER_THE_ROLES(failing("mmm_app").withCopyToContainer(Transferable.of("drop schema public;"),
        "/docker-entrypoint-initdb.d/00-no-schema.sql"), "schema \"public\" does not exist");

    private final PostgreSQLContainer container;
    private final String error;

    Failure(PostgreSQLContainer container, String error) {
      this.container = container;
      this.error = error;
    }
  }

  private static ExecResult healthDuringInitialization;

  /** The gate comes first: a container that ends too soon would be a failed start for Testcontainers. */
  private static PostgreSQLContainer failing(String app) {
    return database("mmm_owner", app, 0755).withCopyToContainer(GATE, "/docker-entrypoint-initdb.d/00-gate.sh");
  }

  private static PostgreSQLContainer database(String owner, String app, int scriptMode) {
    return PostgresContainers.create()
        .withEnv("DB_OWNER_USER", owner).withEnv("DB_OWNER_PASSWORD", OWNER_PASSWORD)
        .withEnv("DB_APP_USER", app).withEnv("DB_APP_PASSWORD", APP_PASSWORD)
        .withCopyFileToContainer(MountableFile.forHostPath("ops/db/init/01-roles.sh", scriptMode), SCRIPT)
        .withCopyFileToContainer(MountableFile.forHostPath("ops/db/pg_hba.conf", 0644), "/etc/postgresql/pg_hba.conf")
        .withCommand(strings(COMPOSE.get("command")).toArray(String[]::new))
        .withCreateContainerCmdModifier(cmd -> cmd.withUser("postgres"))
        .waitingFor(Wait.forSuccessfulCommand("test -e /tmp/paused"));
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> postgresOfCompose() {
    try (Reader file = Files.newBufferedReader(Path.of("compose.yaml"))) {
      Map<String, Object> compose = new Yaml(new SafeConstructor(new LoaderOptions())).load(file);
      return ((Map<String, Map<String, Object>>) compose.get("services")).get("postgres");
    } catch (IOException e) {
      throw new IllegalStateException("compose.yaml cannot be read", e);
    }
  }

  private static String healthcheck() {
    var test = strings(((Map<?, ?>) COMPOSE.get("healthcheck")).get("test"));
    assertThat(test).hasSize(2).startsWith("CMD-SHELL");
    return test.getLast().replace("$$", "$"); // as Compose does
  }

  private static List<String> strings(Object list) {
    return ((List<?>) list).stream().map(String::valueOf).toList();
  }

  @BeforeAll
  static void start() throws Exception {
    NORMAL.start();
    healthDuringInitialization = shell(NORMAL, HEALTHCHECK);
    var ready = shell(NORMAL, "touch /tmp/go; for i in $(seq 60); do pg_isready -q -h 127.0.0.1 && exit 0; sleep 1; done; exit 1");
    assertThat(ready.getExitCode()).as("ready after the initialization").isZero();

    for (var failure : Failure.values()) {
      failAndStartAgain(failure, failure.container);
    }
  }

  /**
   * In compose.yaml Docker does the second start, after a pause that doubles with every quick failure. Here
   * the test does it, on the same volume. The published port can change with it: only exec, inspect and logs.
   */
  private static void failAndStartAgain(Failure failure, PostgreSQLContainer container) {
    container.start();
    // Opens the gate. Not with exec: that could break off, because the container ends soon after.
    container.copyFileToContainer(Transferable.of(""), "/tmp/go");

    phase(failure + ", first start: the failed initialization ends the container")
        .untilAsserted(() -> assertThat(state(container).getRunning()).as("running").isFalse());
    assertThat(state(container).getExitCodeLong()).as(failure + ", first start: exit code").isNotZero();

    container.getDockerClient().startContainerCmd(container.getContainerId()).exec();
    phase(failure + ", second start: the server answers over the network")
        .ignoreExceptionsInstanceOf(DockerException.class) // an exec can come too early
        .untilAsserted(() -> assertThat(shell(container, "pg_isready -q -h 127.0.0.1").getExitCode())
            .as("pg_isready").isZero());
  }

  private static ConditionFactory phase(String description) {
    return await(description).atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofSeconds(1));
  }

  private static InspectContainerResponse.ContainerState state(PostgreSQLContainer container) {
    return container.getCurrentContainerInfo().getState();
  }

  @AfterAll
  static void stop() {
    NORMAL.stop();
    for (var failure : Failure.values()) {
      failure.container.stop();
    }
  }

  private static ExecResult shell(PostgreSQLContainer container, String command) throws Exception {
    return container.execInContainer("/bin/sh", "-c", command);
  }

  private static List<String> query(String role, String password, String sql) throws SQLException {
    try (var connection = DriverManager.getConnection(NORMAL.getJdbcUrl(), role, password);
        var statement = connection.createStatement()) {
      var values = new ArrayList<String>();
      if (statement.execute(sql)) {
        var rows = statement.getResultSet();
        while (rows.next()) {
          values.add(rows.getString(1));
        }
      }
      return values;
    }
  }

  private static List<String> asOwner(String sql) throws SQLException {
    return query(OWNER, OWNER_PASSWORD, sql);
  }

  private static List<String> asApplication(String sql) throws SQLException {
    return query(APP, APP_PASSWORD, sql);
  }

  @Test
  void bothRolesCanOnlyLogIn() throws Exception {
    assertThat(asOwner("select rolname from pg_roles where rolname !~ '^pg_' and rolcanlogin and not (rolsuper "
        + "or rolcreatedb or rolcreaterole or rolreplication or rolbypassrls)")).containsExactlyInAnyOrder(OWNER, APP);
  }

  @Test
  void nobodyElseMayConnectToADatabase() throws Exception {
    // Without an ACL the defaults apply, and they let PUBLIC connect.
    assertThat(asOwner("select d.datname from pg_database d, aclexplode(coalesce(d.datacl, acldefault('d', d.datdba))) a "
        + "where d.datallowconn and a.grantee = 0")).isEmpty();
  }

  @Test
  void theApplicationWorksWithDataInTheSchemaOfTheOwner() throws Exception {
    assertThat(asOwner("select pg_get_userbyid(nspowner) from pg_namespace where nspname = 'public'"))
        .containsExactly(OWNER);
    asOwner("create table later (id serial primary key, v int)");

    assertThat(asApplication("insert into later (v) values (1) returning id")).containsExactly("1");
    asApplication("update later set v = 2");
    assertThat(asApplication("select v from later")).containsExactly("2");
    asApplication("delete from later");

    for (String sql : List.of("truncate later", "create table mine (id int)")) {
      var refused = catchThrowableOfType(SQLException.class, () -> asApplication(sql));
      assertThat(refused == null ? "allowed" : refused.getSQLState()).as(sql).isEqualTo("42501");
    }
  }

  /** Over the Unix socket the server of the initialization would answer, and migrate would start too early. */
  @Test
  void theDatabaseIsHealthyOnlyAfterTheInitialization() throws Exception {
    assertThat(healthDuringInitialization.getExitCode()).as("during the initialization").isNotZero();

    var health = shell(NORMAL, HEALTHCHECK);

    assertThat(health.getExitCode()).as(health.getStderr()).isZero();
  }

  /** pg_isready would not notice it. */
  @Test
  void aWrongPasswordIsNotHealthy() throws Exception {
    assertThat(shell(NORMAL, "DB_APP_PASSWORD=wrong; " + HEALTHCHECK).getExitCode()).isNotZero();
  }

  /** Every user of the host can read arguments. */
  @Test
  void noPasswordIsAnArgument() throws Exception {
    var script = shell(NORMAL, "PATH=/opt:$PATH; sh " + SCRIPT);
    var health = shell(NORMAL, "PATH=/opt:$PATH; " + HEALTHCHECK);

    assertThat(script.getStdout()).contains("--single-transaction", "--set=VERBOSITY=terse")
        .doesNotContain(OWNER_SECRET, APP_SECRET, NORMAL.getPassword());
    assertThat(health.getStdout()).contains(APP).doesNotContain(OWNER_SECRET, APP_SECRET, NORMAL.getPassword());
  }

  @ParameterizedTest
  @ValueSource(strings = {"DB_APP_USER=\"$DB_OWNER_USER\"", "DB_APP_USER=\"$POSTGRES_USER\"",
      "DB_OWNER_USER=\"$POSTGRES_USER\""})
  void equalNamesAreRefused(String equal) throws Exception {
    var executed = shell(NORMAL, "PATH=/opt:$PATH; " + equal + "; sh " + SCRIPT);
    var sourced = NORMAL.execInContainer("bash", "-c", "PATH=/opt:$PATH; " + equal + "; . " + SCRIPT + "; echo went on");

    for (var result : List.of(executed, sourced)) {
      assertThat(result.getExitCode()).isEqualTo(1);
      assertThat(result.getStdout()).as("psql was called, or the entrypoint went on").isEmpty();
      assertThat(result.getStderr()).contains("must be three different names", "The database volume is INCOMPLETE")
          .doesNotContain(OWNER_SECRET, APP_SECRET, NORMAL.getPassword());
    }
  }

  @ParameterizedTest
  @EnumSource
  void aFailedInitializationLeavesNoRole(Failure failure) throws Exception {
    var roles = shell(failure.container, "PGPASSWORD=\"$POSTGRES_PASSWORD\" psql -X -w -At -U \"$POSTGRES_USER\" "
        + "-d \"$POSTGRES_DB\" -c \"select rolname from pg_roles where rolname !~ '^pg_'\"");

    assertThat(roles.getStdout().strip()).as(roles.getStderr()).isEqualTo(failure.container.getUsername());
  }

  /** Nothing else starts then: in compose.yaml migrate waits for service_healthy, the backend for migrate. */
  @ParameterizedTest
  @EnumSource
  void aFailedInitializationIsNeverHealthy(Failure failure) throws Exception {
    assertThat(shell(failure.container, HEALTHCHECK).getExitCode()).isNotZero();
  }

  @ParameterizedTest
  @EnumSource
  void theLogNamesTheFailureButNoPassword(Failure failure) {
    String log = failure.container.getLogs();

    // Not with assertThat(log): a failure would print the whole log.
    assertThat(log.contains(failure.error)).as("the expected failure").isTrue();
    assertThat(log.contains("The database volume is INCOMPLETE")).as("what to do").isTrue();
    assertNoPasswordInTheLog(failure.container);
  }

  @Test
  void theLogOfANormalStartContainsNoPassword() {
    assertNoPasswordInTheLog(NORMAL);
  }

  private static void assertNoPasswordInTheLog(PostgreSQLContainer container) {
    String log = container.getLogs();
    assertThat(log.contains(OWNER_SECRET)).as("password of the owner in the log").isFalse();
    assertThat(log.contains(APP_SECRET)).as("password of the application in the log").isFalse();
    assertThat(log.contains(container.getPassword())).as("password of the superuser in the log").isFalse();
  }
}
