package com.massivemarketmanager.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

/** Only exactly "open" opens public sign-up (#244). */
@ExtendWith(OutputCaptureExtension.class)
class PublicSignUpTest {

  private final ApplicationContextRunner context = new ApplicationContextRunner().withBean(PublicSignUp.class);

  @Test
  void openOpens(CapturedOutput output) {
    context.withPropertyValues("app.auth.public-sign-up=open")
        .run(c -> assertThat(c.getBean(PublicSignUp.class).isOpen()).isTrue());
    assertThat(output.getAll()).doesNotContain("stays closed");
  }

  @Test
  void aMissingValueMeansClosed() {
    context.run(c -> assertThat(c.getBean(PublicSignUp.class).isOpen()).isFalse());
  }

  @ParameterizedTest
  @ValueSource(strings = {"Open", "OPEN", "open ", "opne", "true", "yes", "1", "on"})
  void everythingElseMeansClosedAndIsReported(String value, CapturedOutput output) {
    assertThat(new PublicSignUp(value).isOpen()).isFalse();
    assertThat(output.getAll()).contains("public sign-up stays closed");
  }

  /** The name compose.yaml uses for the dev service. */
  @Test
  void theEnvironmentVariableOfComposeIsRead() {
    context.withInitializer(c -> ((StandardEnvironment) c.getEnvironment()).getPropertySources()
            .addFirst(new SystemEnvironmentPropertySource("test-systemEnvironment",
                Map.of("APP_AUTH_PUBLIC_SIGN_UP", "open"))))
        .run(c -> assertThat(c.getBean(PublicSignUp.class).isOpen()).isTrue());
  }
}
