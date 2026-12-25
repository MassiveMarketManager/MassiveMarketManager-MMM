package com.massivemarketmanager.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.massivemarketmanager.backend.config.SecurityConfig;
import com.massivemarketmanager.backend.config.TimeConfig;
import com.massivemarketmanager.backend.limits.KnownDevices;
import com.massivemarketmanager.backend.limits.Limit;
import com.massivemarketmanager.backend.limits.Limiter;
import com.massivemarketmanager.backend.user.AccountStatus;
import com.massivemarketmanager.backend.user.CurrentUserService;
import com.massivemarketmanager.backend.user.User;
import com.massivemarketmanager.backend.user.UserRepository;
import java.net.URI;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration;
import org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterAutoConfiguration;
import org.springframework.boot.security.autoconfigure.web.servlet.ServletWebSecurityAutoConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

/** Public sign-up without any setting (#244): closed, and the same answer whatever is sent. */
@WebMvcTest(controllers = AuthController.class)
@Import({SecurityConfig.class, KnownDevices.class, AccessTokens.class, RefreshTokenSigner.class, TimeConfig.class,
    Limiter.class})
@TestPropertySource(properties = "security.jwt.secret=dGhlIHNlY3JldCBvZiB0aGUgdGVzdHMsIDMyIGJ5dGVzIQ==")
@ImportAutoConfiguration({SecurityAutoConfiguration.class, ServletWebSecurityAutoConfiguration.class,
    SecurityFilterAutoConfiguration.class})
class SignUpByInvitationWebTest {

  private static final String REFUSED = "403|{\"error\":\"SIGN_UP_BY_INVITATION\"}|application/json|no-store|null";

  @Autowired MockMvc mvc;
  @MockitoSpyBean Limiter limiter;
  @MockitoBean AuthService authService;
  @MockitoBean VerificationService verificationService;
  @MockitoBean CurrentUserService currentUserService;
  @MockitoBean UserRepository users;
  @MockitoBean TokenService tokenService;

  /** Everything a client could tell two answers apart by. */
  private String signUp(String path, String body) throws Exception {
    MockHttpServletResponse r = mvc.perform(post(URI.create(path)).contentType(MediaType.APPLICATION_JSON)
        .content(body)).andReturn().getResponse();
    return r.getStatus() + "|" + r.getContentAsString() + "|" + r.getContentType() + "|"
        + r.getHeader("Cache-Control") + "|" + r.getHeader("Retry-After");
  }

  @ParameterizedTest
  @EnumSource(AccountStatus.class)
  void theAnswerIsTheSameForAKnownAddressInEveryStatus(AccountStatus status) throws Exception {
    var user = User.builder().id(1L).email("known@example.com").accountStatus(status).build();
    when(users.findByEmail(anyString())).thenReturn(Optional.of(user));
    when(users.findByEmailForUpdate(anyString())).thenReturn(Optional.of(user));

    assertThat(signUp("/api/auth/sign-up", "{\"email\":\"known@example.com\"}")).isEqualTo(REFUSED);
    verifyNoInteractions(authService, verificationService, users); // nobody even asked
  }

  /** Refused before the body is read: validation and JSON parsing must not answer first. */
  @ParameterizedTest
  @ValueSource(strings = {"{\"email\":\"new@example.com\"}", "{\"email\":\"not an address\"}", "{\"email\":null}",
      "{}", "{nonsense", ""})
  void theAnswerIsTheSameForAnyBody(String body) throws Exception {
    assertThat(signUp("/api/auth/sign-up", body)).isEqualTo(REFUSED);
    verifyNoInteractions(authService, verificationService, users);
  }

  @ParameterizedTest
  @ValueSource(strings = {"/api/auth/%73ign-up", "/api/auth/sign%2Dup"})
  void otherSpellingsOfThePathAreRefusedToo(String path) throws Exception {
    assertThat(signUp(path, "{\"email\":\"new@example.com\"}")).isEqualTo(REFUSED);
    verifyNoInteractions(authService);
  }

  /** Nobody gets "too many attempts" instead of the real reason, and nothing is used up. */
  @Test
  void refusedSignUpsUseUpNoSignUpLimit() throws Exception {
    for (int i = 0; i < 30; i++) {
      assertThat(signUp("/api/auth/sign-up", "{\"email\":\"new@example.com\"}")).isEqualTo(REFUSED);
    }
    verify(limiter, never()).take(any(), eq(Limit.SIGN_UP));
    verify(limiter, never()).tryTakeSignUp();
  }

  /** Control: the other endpoints are not affected. */
  @Test
  void confirmingStillWorks() throws Exception {
    assertThat(signUp("/api/auth/verify/check", "{\"token\":\"t\"}")).startsWith("204|");
    verify(verificationService, atLeastOnce()).check("t");
  }
}
