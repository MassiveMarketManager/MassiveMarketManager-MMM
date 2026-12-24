package com.massivemarketmanager.backend.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.massivemarketmanager.backend.auth.RefreshTokenRepository;
import com.massivemarketmanager.backend.auth.TokenServiceImpl;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mockito;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.context.PropertyPlaceholderAutoConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.StandardEnvironment;

/**
 * Starts a real {@link SpringApplication} with only the bean that owns the secret, so the whole
 * startup path is covered: the check runs during startup, the failure analyzer registered in
 * META-INF/spring.factories produces the report, and the value appears nowhere in the output.
 */
@ExtendWith(OutputCaptureExtension.class)
class SecretStartupTest {

  // PropertyPlaceholderAutoConfiguration: as in the application, an unknown placeholder is an error.
  @Configuration(proxyBeanMethods = false)
  @ImportAutoConfiguration(PropertyPlaceholderAutoConfiguration.class)
  @Import(TokenServiceImpl.class)
  static class JwtOnly {
    @Bean
    RefreshTokenRepository refreshTokenRepository() {
      return Mockito.mock(RefreshTokenRepository.class);
    }
  }

  private static ConfigurableApplicationContext start(String jwtSecret) {
    var app = new SpringApplication(JwtOnly.class);
    app.setWebApplicationType(WebApplicationType.NONE);
    // No application.properties: it imports Vault, which is not part of this test.
    return app.run("--spring.config.location=optional:classpath:/none/", "--security.jwt.secret=" + jwtSecret);
  }

  /** With the real application.properties, where the secret comes from JWT_SECRET; Vault is switched off. */
  private static ConfigurableApplicationContext startWithRealSettings(String... settings) {
    var app = new SpringApplication(JwtOnly.class);
    app.setWebApplicationType(WebApplicationType.NONE);
    // Empty: a JWT_SECRET set on the computer that runs the tests must not decide the result.
    app.setEnvironment(new StandardEnvironment() {
      @Override
      protected void customizePropertySources(MutablePropertySources propertySources) {
      }
    });
    // on-not-found: the import vault:// is mandatory, also while Vault is switched off.
    return app.run(Stream.concat(
        Stream.of("--spring.config.location=file:src/main/resources/application.properties",
            "--spring.cloud.vault.enabled=false", "--spring.config.on-not-found=ignore"),
        Stream.of(settings)).toArray(String[]::new));
  }

  private static String random(int bytes) {
    byte[] b = new byte[bytes];
    new SecureRandom().nextBytes(b);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
  }

  @Test
  void shortJwtSecretStopsTheStartupWithAReportAndWithoutTheValue(CapturedOutput output) {
    String value = random(16);

    assertThatThrownBy(() -> start(value))
        .hasRootCauseInstanceOf(InvalidSecretException.class);

    assertThat(output.getOut() + output.getErr())
        .contains("APPLICATION FAILED TO START")
        .contains("The secret JWT_SECRET must decode to at least 32 bytes, but has 16.")
        .doesNotContain(value);
  }

  @Test
  void repeatedPatternAsJwtSecretStopsTheStartupWithAReportAndWithoutTheValue(CapturedOutput output) {
    String value = Base64.getEncoder().encodeToString(new byte[32]); // all zero bytes

    assertThatThrownBy(() -> start(value))
        .hasRootCauseInstanceOf(InvalidSecretException.class);

    assertThat(output.getOut() + output.getErr())
        .contains("APPLICATION FAILED TO START")
        .contains("The secret JWT_SECRET is a repeated pattern")
        .doesNotContain(value);
  }

  @Test
  void missingJwtSecretStopsTheStartup() {
    assertThatThrownBy(() -> startWithRealSettings())
        .rootCause()
        .hasMessageContaining("Could not resolve placeholder 'JWT_SECRET'");
  }

  @Test
  void emptyJwtSecretStopsTheStartupWithAReport(CapturedOutput output) {
    assertThatThrownBy(() -> startWithRealSettings("--JWT_SECRET="))
        .hasRootCauseInstanceOf(InvalidSecretException.class);

    assertThat(output.getOut() + output.getErr())
        .contains("APPLICATION FAILED TO START")
        .contains("The secret JWT_SECRET is missing or empty.");
  }

  /** Also the control for the two tests above: nothing else in the real settings stops this start. */
  @Test
  void validJwtSecretStarts() {
    try (var alone = start(random(48));
         var realSettings = startWithRealSettings("--JWT_SECRET=" + random(48))) {
      assertThat(alone.isActive()).isTrue();
      assertThat(realSettings.isActive()).isTrue();
    }
  }
}
