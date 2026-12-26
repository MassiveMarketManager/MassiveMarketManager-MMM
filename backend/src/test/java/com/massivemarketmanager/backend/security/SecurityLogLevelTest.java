package com.massivemarketmanager.backend.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.massivemarketmanager.backend.config.TimeConfig;
import com.massivemarketmanager.backend.security.SecurityLog.Event;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.logging.LogLevel;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.mock.web.MockHttpServletRequest;

/** A general log level must not switch the security events off. With the real application.properties. */
@ExtendWith(OutputCaptureExtension.class)
class SecurityLogLevelTest {

  private static final String OTHER = "another-logger";

  @Configuration(proxyBeanMethods = false)
  @Import({SecurityLog.class, TimeConfig.class})
  static class OnlyTheLog {
  }

  private final LoggingSystem logging = LoggingSystem.get(getClass().getClassLoader());
  private LogLevel rootBefore;
  private LogLevel eventsBefore;

  @BeforeEach
  void rememberTheLevels() {
    rootBefore = levelOf(LoggingSystem.ROOT_LOGGER_NAME);
    eventsBefore = levelOf(SecurityLog.LOGGER);
  }

  /** The levels belong to the whole JVM, so to every test that comes after this one. */
  @AfterEach
  void putTheLevelsBack() {
    logging.setLogLevel(LoggingSystem.ROOT_LOGGER_NAME, rootBefore);
    logging.setLogLevel(SecurityLog.LOGGER, eventsBefore);
  }

  private LogLevel levelOf(String logger) {
    var configuration = logging.getLoggerConfiguration(logger);
    return configuration == null ? null : configuration.getConfiguredLevel();
  }

  @Test
  void aGeneralLevelDoesNotSwitchTheEventsOff(CapturedOutput output) {
    var app = new SpringApplication(OnlyTheLog.class);
    app.setWebApplicationType(WebApplicationType.NONE);
    app.setEnvironment(new StandardEnvironment() {
      @Override
      protected void customizePropertySources(MutablePropertySources sources) {
        // Instead of the environment of this computer, and spelled as in compose.yaml.
        sources.addLast(new SystemEnvironmentPropertySource(SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
            Map.of("LOGGING_LEVEL_ROOT", "WARN")));
      }
    });
    var request = new MockHttpServletRequest();
    request.setRemoteAddr("203.0.113.7");

    try (var context = app.run("--spring.config.location=file:src/main/resources/application.properties")) {
      LoggerFactory.getLogger(OTHER).info("hidden by the general level");
      context.getBean(SecurityLog.class).success(Event.SIGN_IN, 17L, 170L, request);
    }

    assertThat(output.getAll()).contains("event=SIGN_IN outcome=SUCCESS reason=- user=17 session=170 client=203.0.113.7")
        .doesNotContain("hidden by the general level");
  }
}
