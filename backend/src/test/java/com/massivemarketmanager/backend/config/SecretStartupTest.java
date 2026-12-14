package com.massivemarketmanager.backend.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.massivemarketmanager.backend.auth.RefreshTokenRepository;
import com.massivemarketmanager.backend.auth.TokenServiceImpl;
import com.massivemarketmanager.backend.encryption.CryptoService;
import java.security.SecureRandom;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mockito;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/**
 * Starts a real {@link SpringApplication} with only the bean that owns the secret, so the whole
 * startup path is covered: the check runs during startup, the failure analyzer registered in
 * META-INF/spring.factories produces the report, and the value appears nowhere in the output.
 */
@ExtendWith(OutputCaptureExtension.class)
class SecretStartupTest {

  @Configuration(proxyBeanMethods = false)
  @Import(TokenServiceImpl.class)
  static class JwtOnly {
    @Bean
    RefreshTokenRepository refreshTokenRepository() {
      return Mockito.mock(RefreshTokenRepository.class);
    }
  }

  @Configuration(proxyBeanMethods = false)
  @Import(CryptoService.class)
  static class MasterKeyOnly {
  }

  private static ConfigurableApplicationContext start(Class<?> config, String property, String value) {
    var app = new SpringApplication(config);
    app.setWebApplicationType(WebApplicationType.NONE);
    // No application.properties: it imports Vault, which is not part of this test.
    return app.run("--spring.config.location=optional:classpath:/none/", "--" + property + "=" + value);
  }

  private static String random(int bytes) {
    byte[] b = new byte[bytes];
    new SecureRandom().nextBytes(b);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
  }

  @Test
  void shortJwtSecretStopsTheStartupWithAReportAndWithoutTheValue(CapturedOutput output) {
    String value = random(16);

    assertThatThrownBy(() -> start(JwtOnly.class, "security.jwt.secret", value))
        .hasRootCauseInstanceOf(InvalidSecretException.class);

    assertThat(output.getOut() + output.getErr())
        .contains("APPLICATION FAILED TO START")
        .contains("The secret JWT_SECRET must decode to at least 32 bytes, but has 16.")
        .doesNotContain(value);
  }

  @Test
  void wrongMasterKeyStopsTheStartupWithAReportAndWithoutTheValue(CapturedOutput output) {
    String value = Base64.getEncoder().encodeToString(new byte[32]); // all zero bytes

    assertThatThrownBy(() -> start(MasterKeyOnly.class, "APP_MASTER_KEY_B64", value))
        .hasRootCauseInstanceOf(InvalidSecretException.class);

    assertThat(output.getOut() + output.getErr())
        .contains("APPLICATION FAILED TO START")
        .contains("The secret APP_MASTER_KEY_B64 is a repeated pattern")
        .doesNotContain(value);
  }

  @Test
  void validSecretsStart() {
    try (var jwt = start(JwtOnly.class, "security.jwt.secret", random(48));
         var crypto = start(MasterKeyOnly.class, "APP_MASTER_KEY_B64",
             Base64.getEncoder().encodeToString(Base64.getUrlDecoder().decode(random(32))))) {
      assertThat(jwt.isActive()).isTrue();
      assertThat(crypto.isActive()).isTrue();
    }
  }
}
