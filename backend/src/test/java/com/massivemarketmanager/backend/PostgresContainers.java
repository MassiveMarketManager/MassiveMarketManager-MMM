package com.massivemarketmanager.backend;

import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import java.io.IOException;
import java.sql.Connection;
import java.util.Arrays;
import java.util.Comparator;
import java.util.UUID;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/** PostgreSQL containers for tests, like the one of compose.yaml, and the real migrations. */
public final class PostgresContainers {

  /** The image of compose.yaml, pinned by digest. */
  private static final DockerImageName IMAGE = DockerImageName
      .parse("postgres:16.16-alpine3.25@sha256:38fc304aa5b136f221507ef048367b45c83eb46f171b72bb944de128966a79d6")
      .asCompatibleSubstituteFor("postgres");

  private PostgresContainers() {
  }

  /** Not started yet. */
  public static PostgreSQLContainer create() {
    return new PostgreSQLContainer(IMAGE)
        // A random password per run, and the port published on the loopback interface only: the
        // default is all interfaces with the well-known password "test", reachable from the local
        // network for as long as the container runs (also after a killed run, since Ryuk is off).
        .withPassword(UUID.randomUUID().toString())
        .withCreateContainerCmdModifier(cmd -> cmd.getHostConfig().withPortBindings(
            new PortBinding(Ports.Binding.bindIp("127.0.0.1"), ExposedPort.tcp(5432))));
  }

  /** Applies V1, V2, ... in version order, as Flyway would (afterMigrate only manages grants). */
  public static void migrate(Connection c, int lastVersion) throws IOException {
    Resource[] scripts = new PathMatchingResourcePatternResolver().getResources("classpath:db/migration/V*__*.sql");
    Arrays.sort(scripts, Comparator.comparingInt(PostgresContainers::version));
    for (Resource script : scripts) {
      if (version(script) <= lastVersion) {
        ScriptUtils.executeSqlScript(c, script);
      }
    }
  }

  private static int version(Resource script) {
    String name = script.getFilename();
    return Integer.parseInt(name.substring(1, name.indexOf("__")));
  }
}
