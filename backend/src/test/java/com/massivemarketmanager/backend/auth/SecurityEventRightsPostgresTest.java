package com.massivemarketmanager.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.massivemarketmanager.backend.PostgresContainers;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

/**
 * What the application role may do with security_events (#244). A database of its own, set up like
 * production: roles and default privileges from ops/db/init/01-roles.sh, migrations as the schema
 * owner, then afterMigrate.sql. The shared test database works as superuser, for which no privilege
 * matters.
 */
class SecurityEventRightsPostgresTest {

  private static final String OWNER = "mmm_owner";
  private static final String APP = "mmm_app";
  private static final String OWNER_PASSWORD = UUID.randomUUID().toString();
  private static final String APP_PASSWORD = UUID.randomUUID().toString();

  private static final PostgreSQLContainer POSTGRES = PostgresContainers.create()
      .withEnv("DB_OWNER_USER", OWNER).withEnv("DB_OWNER_PASSWORD", OWNER_PASSWORD)
      .withEnv("DB_APP_USER", APP).withEnv("DB_APP_PASSWORD", APP_PASSWORD)
      .withCopyFileToContainer(MountableFile.forHostPath("ops/db/init/01-roles.sh", 0755),
          "/docker-entrypoint-initdb.d/01-roles.sh");

  private static final String INSERT =
      "insert into security_events (event, user_id, occurred_at) values ('INVITED', 1, now())";

  @BeforeAll
  static void migrateLikeFlyway() throws Exception {
    POSTGRES.start();
    try (Connection owner = connect(OWNER, OWNER_PASSWORD)) {
      owner.createStatement().execute("create table flyway_schema_history (installed_rank int)"); // Flyway's own
      PostgresContainers.migrate(owner, Integer.MAX_VALUE);
      String callback = new ClassPathResource("db/migration/afterMigrate.sql").getContentAsString(StandardCharsets.UTF_8)
          .replace("${app_role}", APP);
      ScriptUtils.executeSqlScript(owner, new ByteArrayResource(callback.getBytes(StandardCharsets.UTF_8)));
    }
  }

  @AfterAll
  static void stop() {
    POSTGRES.stop();
  }

  private static Connection connect(String role, String password) throws SQLException {
    return DriverManager.getConnection(POSTGRES.getJdbcUrl(), role, password);
  }

  private static void asApplication(String sql) throws SQLException {
    try (Connection app = connect(APP, APP_PASSWORD); var statement = app.createStatement()) {
      statement.execute(sql);
    }
  }

  @Test
  void theApplicationMayAddAndReadEvents() {
    assertThatCode(() -> asApplication(INSERT)).doesNotThrowAnyException();
    assertThatCode(() -> asApplication("select * from security_events")).doesNotThrowAnyException();
  }

  @ParameterizedTest
  @ValueSource(strings = {
      "update security_events set user_id = 2",
      "delete from security_events",
      "truncate security_events",
      "drop table security_events",
      "alter table security_events disable trigger all",
      "create trigger t before insert on security_events for each row execute function suppress_redundant_updates_trigger()"})
  void theApplicationCannotChangeOrRemoveEvents(String sql) throws Exception {
    asApplication(INSERT);

    var refused = catchThrowableOfType(SQLException.class, () -> asApplication(sql));

    assertThat(refused == null ? "allowed" : refused.getSQLState()).isEqualTo("42501"); // insufficient_privilege
  }

  /** The complete list, so a right nobody thought of is noticed as well. */
  @Test
  void theApplicationRoleHasExactlyTheseRights() throws Exception {
    try (Connection owner = connect(OWNER, OWNER_PASSWORD); var statement = owner.createStatement();
        var rows = statement.executeQuery("select string_agg(a.privilege_type, ',' order by a.privilege_type) "
            + "from pg_class c, aclexplode(c.relacl) a where c.relname = 'security_events' and a.grantee = 'mmm_app'::regrole")) {
      rows.next();
      assertThat(rows.getString(1)).isEqualTo("INSERT,SELECT");
    }
  }

  /** Control: an ordinary table, so the refusals above come from afterMigrate.sql and not from the setup. */
  @Test
  void otherTablesCanBeChangedByTheApplication() {
    assertThatCode(() -> asApplication("delete from auth_mail_outbox")).doesNotThrowAnyException();
  }

  /** #103: V8 grants nothing itself, the default privileges have to cover the new table. */
  @Test
  void theApplicationCanWorkWithSessions() {
    assertThatCode(() -> asApplication("""
        insert into users (account_status, created_at, email, user_role, updated_at, version)
          values ('ACTIVE', now(), 'sessions@example.com', 'USER', now(), 0);
        insert into sessions (user_id, created_at, expires_at, last_activity_at)
          select id, now(), now() + interval '4 hours', now() from users where email = 'sessions@example.com';
        insert into refresh_token (session_id, token_hash, created_at, expires_at)
          select id, 'h', now(), now() + interval '1 hour' from sessions;
        select id from users for no key update;
        select * from sessions;
        update sessions set ended_at = now();
        delete from sessions;""")).doesNotThrowAnyException();
  }
}
