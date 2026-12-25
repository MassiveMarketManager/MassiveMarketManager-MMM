package com.massivemarketmanager.backend.exception;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.massivemarketmanager.backend.auth.AccessTokens;
import com.massivemarketmanager.backend.auth.AuthController;
import com.massivemarketmanager.backend.auth.AuthService;
import com.massivemarketmanager.backend.auth.RefreshTokenSigner;
import com.massivemarketmanager.backend.auth.TokenService;
import com.massivemarketmanager.backend.auth.VerificationService;
import com.massivemarketmanager.backend.config.SecurityConfig;
import com.massivemarketmanager.backend.config.TimeConfig;
import com.massivemarketmanager.backend.limits.KnownDevices;
import com.massivemarketmanager.backend.limits.Limiter;
import com.massivemarketmanager.backend.user.CurrentUserService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration;
import org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterAutoConfiguration;
import org.springframework.boot.security.autoconfigure.web.servlet.ServletWebSecurityAutoConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Requests that fail validation must not write the rejected values to the log: for sign-in and
 * verification the rejected value is the user's password. Uses the real application.properties.
 */
@WebMvcTest(controllers = AuthController.class)
@Import({SecurityConfig.class, GlobalExceptionHandler.class, Limiter.class, KnownDevices.class, AccessTokens.class,
    RefreshTokenSigner.class, TimeConfig.class})
@ImportAutoConfiguration({SecurityAutoConfiguration.class, ServletWebSecurityAutoConfiguration.class,
    SecurityFilterAutoConfiguration.class})
@TestPropertySource(
    locations = "file:src/main/resources/application.properties",
    properties = {"security.jwt.secret=dGhlIHNlY3JldCBvZiB0aGUgdGVzdHMsIDMyIGJ5dGVzIQ==",
        "app.auth.public-sign-up=open"}) // otherwise sign-up is refused before anything is validated
@ExtendWith(OutputCaptureExtension.class)
class NoSecretsInLogsTest {

  @Autowired MockMvc mvc;

  @MockitoBean AuthService authService;
  @MockitoBean VerificationService verificationService;
  @MockitoBean CurrentUserService currentUserService;
  @MockitoBean TokenService tokenService;

  private int send(String path, String json) throws Exception {
    return mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(json))
        .andReturn().getResponse().getStatus();
  }

  @Test
  void rejectedPasswordsAndAddressesAreNotLogged(CapturedOutput output) throws Exception {
    assertThat(send("/api/auth/sign-in", "{\"email\":\"alice@example.com\",\"password\":\"Sh0rtPw"
        + "x".repeat(130) + "\"}")).isEqualTo(400); // over the maximum
    assertThat(send("/api/auth/verify",
        "{\"token\":\"t\",\"email\":\"alice@example.com\",\"password\":\"An0ther\"}")).isEqualTo(400);
    assertThat(send("/api/auth/sign-up", "{\"email\":\"\\\"odd,local\\\"@example.com\"}")).isEqualTo(400);
    assertThat(send("/api/auth/sign-in", "{\"email\":\"alice@example.com\",\"password\":\"Br0ken")).isEqualTo(400);

    assertThat(output.getAll()).doesNotContain("Sh0rtPw", "An0ther", "odd,local", "Br0ken", "rejected value");
  }
}
