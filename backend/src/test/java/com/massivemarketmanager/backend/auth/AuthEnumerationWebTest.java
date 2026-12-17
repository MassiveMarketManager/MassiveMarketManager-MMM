package com.massivemarketmanager.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.massivemarketmanager.backend.config.PasswordConfig;
import com.massivemarketmanager.backend.config.SecurityConfig;
import com.massivemarketmanager.backend.user.AccountStatus;
import com.massivemarketmanager.backend.user.CurrentUserService;
import com.massivemarketmanager.backend.user.User;
import com.massivemarketmanager.backend.user.UserMapperImpl;
import com.massivemarketmanager.backend.user.UserRepository;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration;
import org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterAutoConfiguration;
import org.springframework.boot.security.autoconfigure.web.servlet.ServletWebSecurityAutoConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Sign-up and sign-in through the real controller, service, password encoder and error handler:
 * the HTTP response must be identical whether an address is unknown or belongs to an account in
 * any status. Only the database and the verification tokens are mocked.
 */
@WebMvcTest(controllers = AuthController.class)
@Import({SecurityConfig.class, PasswordConfig.class, AuthService.class, UserMapperImpl.class})
@ImportAutoConfiguration({SecurityAutoConfiguration.class, ServletWebSecurityAutoConfiguration.class,
    SecurityFilterAutoConfiguration.class})
class AuthEnumerationWebTest {

  private static final String KNOWN = "known@example.com";
  private static final String UNKNOWN = "unknown@example.com";
  private static final String PASSWORD = "the right password";

  @Autowired MockMvc mvc;
  @Autowired PasswordEncoder encoder;

  @MockitoBean UserRepository users;
  @MockitoBean VerificationService verificationService;
  @MockitoBean TokenService tokenService;
  @MockitoBean CurrentUserService currentUserService;

  private void known(AccountStatus status) {
    var user = User.builder().id(1L).email(KNOWN).passwordHash(encoder.encode(PASSWORD)).build();
    user.setAccountStatus(status);
    when(users.findByEmail(KNOWN)).thenReturn(Optional.of(user));
    when(users.findByEmail(UNKNOWN)).thenReturn(Optional.empty());
  }

  private MockHttpServletResponse call(String path, String email, String password) throws Exception {
    return mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON)
            .content("{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}"))
        .andReturn().getResponse();
  }

  /** Status, body and headers that could differ between cases (Location, Content-Type). */
  private static String fingerprint(MockHttpServletResponse r) throws Exception {
    return r.getStatus() + "|" + r.getContentAsString() + "|" + r.getHeader("Location")
        + "|" + r.getContentType();
  }

  @Test
  void signUpAnswersTheSameForEveryAddress() throws Exception {
    List<String> responses = new ArrayList<>();
    for (AccountStatus status : AccountStatus.values()) {
      known(status);
      responses.add(status + " -> " + fingerprint(call("/api/auth/sign-up", KNOWN, "a new password")));
    }
    known(AccountStatus.ACTIVE);
    String unknown = fingerprint(call("/api/auth/sign-up", UNKNOWN, "a new password"));

    assertThat(unknown).isEqualTo("202||null|null");
    assertThat(responses).allSatisfy(r -> assertThat(r).endsWith(" -> " + unknown));
  }

  /** The response never comes earlier than the minimum duration, so timing cannot tell cases apart. */
  @Test
  void signUpNeverAnswersEarlierThanTheMinimumDuration() throws Exception {
    known(AccountStatus.BLOCKED); // the cheapest path: nothing is written
    long start = System.nanoTime();

    call("/api/auth/sign-up", KNOWN, "a new password");

    assertThat(java.time.Duration.ofNanos(System.nanoTime() - start)).isGreaterThanOrEqualTo(
        java.time.Duration.ofMillis(250));
  }

  @Test
  void aLostSignUpRaceAnswersTheSameToo() throws Exception {
    when(users.findByEmail(UNKNOWN)).thenReturn(Optional.empty());
    when(users.saveAndFlush(any())).thenThrow(new DataIntegrityViolationException("ux_users_email"));

    assertThat(fingerprint(call("/api/auth/sign-up", UNKNOWN, "a new password"))).isEqualTo("202||null|null");
  }

  @Test
  void signInWithoutTheRightPasswordAnswersTheSameForEveryAddress() throws Exception {
    known(AccountStatus.ACTIVE);
    String unknown = fingerprint(call("/api/auth/sign-in", UNKNOWN, "some password"));
    assertThat(unknown).startsWith("401|{\"error\":\"INVALID_CREDENTIALS\"}");

    for (AccountStatus status : AccountStatus.values()) {
      known(status);
      assertThat(fingerprint(call("/api/auth/sign-in", KNOWN, "a wrong password")))
          .as(status.name()).isEqualTo(unknown);
    }
  }
}
