package com.massivemarketmanager.backend;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * One PostgreSQL for all tests that extend this class: the version and image of compose.yaml,
 * schema from the real migrations, Hibernate only validates against it. For what H2 cannot show:
 * locks (advisory locks, SKIP LOCKED), races, PostgreSQL-specific SQL.
 *
 * <p>Started once per test JVM and stopped when it exits (Ryuk is disabled, see pom.xml); a killed
 * run can leave it behind: {@code docker ps --filter label=org.testcontainers=true}. Tests
 * share the database, so they use their own rows (unique addresses) and clean up what could
 * disturb others.
 *
 * <p>The Spring context is closed after each class (the annotation is inherited). Spring would keep
 * it, and with it a full connection pool per class: the third one reached the server's limit of 100
 * connections. This way one pool is open at a time, however many classes there are.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
public abstract class PostgresTestDatabase {

  private static final PostgreSQLContainer POSTGRES = start();

  private static PostgreSQLContainer start() {
    var container = PostgresContainers.create();
    container.start();
    Runtime.getRuntime().addShutdownHook(new Thread(container::stop, "stop-test-postgres"));
    try (Connection c = DriverManager.getConnection(container.getJdbcUrl(), container.getUsername(),
        container.getPassword())) {
      PostgresContainers.migrate(c, Integer.MAX_VALUE);
    } catch (Exception e) {
      throw new IllegalStateException("Applying the migrations failed", e);
    }
    return container;
  }

  @DynamicPropertySource
  protected static void database(DynamicPropertyRegistry registry) {
    registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
    registry.add("spring.datasource.username", POSTGRES::getUsername);
    registry.add("spring.datasource.password", POSTGRES::getPassword);
    registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate"); // entities must match the migrations
    registry.add("spring.jpa.show-sql", () -> "false");
    // Kept open also when idle (Hikari's default). With fewer, the threads of a race would wait for
    // connections one after the other instead of meeting in the database.
    registry.add("spring.datasource.hikari.maximum-pool-size", () -> "40");
    // As in application.properties: errors without the server's DETAIL (it quotes values).
    registry.add("spring.datasource.hikari.data-source-properties.logServerErrorDetail", () -> "false");
  }

  /** For tests that start an application of their own. */
  protected static String jdbcUrl() {
    return POSTGRES.getJdbcUrl();
  }

  protected static String username() {
    return POSTGRES.getUsername();
  }

  protected static String password() {
    return POSTGRES.getPassword();
  }

  protected static Connection connect(String jdbcUrl) throws SQLException {
    return DriverManager.getConnection(jdbcUrl, username(), password());
  }
}
