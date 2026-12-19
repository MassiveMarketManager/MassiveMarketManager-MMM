package com.massivemarketmanager.backend;

import java.sql.Connection;
import java.sql.DriverManager;
import java.util.Arrays;
import java.util.Comparator;
import java.util.UUID;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * One PostgreSQL for all tests that extend this class: the version and image of compose.yaml,
 * schema from the real migrations, Hibernate only validates against it. For what H2 cannot show:
 * locks (advisory locks, SKIP LOCKED), races, PostgreSQL-specific SQL.
 *
 * <p>Started once per test JVM and stopped when it exits (Ryuk is disabled, see pom.xml); a killed
 * run can leave it behind: {@code docker ps --filter label=org.testcontainers=true}. Tests
 * share the database, so they use their own rows (unique addresses) and clean up what could
 * disturb others.
 */
public abstract class PostgresTestDatabase {

  /** The image of compose.yaml, pinned by digest. */
  private static final DockerImageName IMAGE = DockerImageName
      .parse("postgres:16.16-alpine3.25@sha256:38fc304aa5b136f221507ef048367b45c83eb46f171b72bb944de128966a79d6")
      .asCompatibleSubstituteFor("postgres");

  private static final PostgreSQLContainer POSTGRES = start();

  private static PostgreSQLContainer start() {
    var container = new PostgreSQLContainer(IMAGE)
        // A random password per run, and the port published on the loopback interface only: the
        // default is all interfaces with the well-known password "test", reachable from the local
        // network for as long as the container runs (also after a killed run, since Ryuk is off).
        .withPassword(UUID.randomUUID().toString())
        .withCreateContainerCmdModifier(cmd -> cmd.getHostConfig().withPortBindings(
            new PortBinding(Ports.Binding.bindIp("127.0.0.1"), ExposedPort.tcp(5432))));
    container.start();
    Runtime.getRuntime().addShutdownHook(new Thread(container::stop, "stop-test-postgres"));
    migrate(container);
    return container;
  }

  /** Applies V1, V2, ... in version order, as Flyway would (afterMigrate only manages grants). */
  private static void migrate(PostgreSQLContainer container) {
    try (Connection c = DriverManager.getConnection(container.getJdbcUrl(), container.getUsername(),
        container.getPassword())) {
      Resource[] scripts = new PathMatchingResourcePatternResolver().getResources("classpath:db/migration/V*__*.sql");
      Arrays.sort(scripts, Comparator.comparingInt(r -> Integer.parseInt(r.getFilename().substring(1, r.getFilename().indexOf("__")))));
      for (Resource script : scripts) {
        ScriptUtils.executeSqlScript(c, script);
      }
    } catch (Exception e) {
      throw new IllegalStateException("Applying the migrations failed", e);
    }
  }

  @DynamicPropertySource
  protected static void database(DynamicPropertyRegistry registry) {
    registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
    registry.add("spring.datasource.username", POSTGRES::getUsername);
    registry.add("spring.datasource.password", POSTGRES::getPassword);
    registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate"); // entities must match the migrations
    registry.add("spring.jpa.show-sql", () -> "false");
    registry.add("spring.datasource.hikari.maximum-pool-size", () -> "40");
    // As in application.properties: errors without the server's DETAIL (it quotes values).
    registry.add("spring.datasource.hikari.data-source-properties.logServerErrorDetail", () -> "false");
  }
}
