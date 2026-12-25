package com.massivemarketmanager.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.massivemarketmanager.backend.config.SecurityConfig;
import com.massivemarketmanager.backend.config.TimeConfig;
import com.massivemarketmanager.backend.limits.KnownDevices;
import com.massivemarketmanager.backend.limits.Limiter;
import com.massivemarketmanager.backend.user.AccountStatus;
import com.massivemarketmanager.backend.user.CurrentUser;
import com.massivemarketmanager.backend.user.CurrentUserService;
import com.massivemarketmanager.backend.user.User;
import com.massivemarketmanager.backend.user.UserController;
import com.massivemarketmanager.backend.user.UserMapperImpl;
import com.massivemarketmanager.backend.user.UserRepository;
import com.massivemarketmanager.backend.user.UserRole;
import jakarta.security.auth.message.AuthException;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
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
import org.springframework.test.web.servlet.MockMvc;

/** Sessions (#103) as a client sees them: the answers to a refresh, and who the current user is. */
@WebMvcTest(controllers = {AuthController.class, UserController.class})
@Import({SecurityConfig.class, KnownDevices.class, AccessTokens.class, RefreshTokenSigner.class, TimeConfig.class,
    Limiter.class, CurrentUserService.class, UserMapperImpl.class})
@TestPropertySource(properties = "security.jwt.secret=dGhlIHNlY3JldCBvZiB0aGUgdGVzdHMsIDMyIGJ5dGVzIQ==")
@ImportAutoConfiguration({SecurityAutoConfiguration.class, ServletWebSecurityAutoConfiguration.class,
    SecurityFilterAutoConfiguration.class})
class SessionWebTest {

  @Autowired MockMvc mvc;
  @Autowired AccessTokens accessTokens;
  @Autowired RefreshTokenSigner refreshTokens;
  @MockitoBean AuthService authService;
  @MockitoBean VerificationService verificationService;
  @MockitoBean TokenService tokenService;
  @MockitoBean UserRepository users;

  private static final String CSRF = "c".repeat(43);

  /** With both cookies and the CSRF header, as the page sends it. What is refused: SessionCookieWebTest. */
  private MockHttpServletResponse send(String path, String token) throws Exception {
    return mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content("{\"inactiveSeconds\":5}")
        .cookie(new Cookie(SessionCookies.REFRESH, token), new Cookie(SessionCookies.CSRF, CSRF))
        .header(CsrfCookie.HEADER, CSRF)).andReturn().getResponse();
  }

  private String token() {
    return refreshTokens.issue(70, 7, Instant.now().plusSeconds(600));
  }

  /** 401 means "sign in", 409 "your other request has the new tokens": a page must not mix them up. */
  @ParameterizedTest
  @CsvSource({"INVALID_REFRESH_TOKEN, 401", "REFRESH_TOKEN_ALREADY_EXCHANGED, 409", "INVALID_INACTIVITY, 400"})
  void aRefusedRefreshSaysWhatToDo(String code, int status) throws Exception {
    when(authService.refresh(any(), anyLong(), any())).thenThrow(new AuthException(code));

    var response = send("/api/auth/session/refresh", token());

    assertThat(response.getStatus()).isEqualTo(status);
    assertThat(response.getContentAsString()).isEqualTo("{\"error\":\"" + code + "\"}");
    // Another tab may have received new cookies a moment ago: a refusal must not touch them.
    assertThat(response.getHeaders("Set-Cookie")).isEmpty();
    assertThat(response.getHeader("Cache-Control")).contains("no-store");
  }

  @Test
  void theTokenOfTheRequestIsExchangedAndUsedToSignOut() throws Exception {
    String token = token();
    when(authService.refresh(any(), anyLong(), any()))
        .thenReturn(new AuthService.Refresh(new AuthResponseDto("a", "Bearer", 900, 14_400, 3_600, null), List.of()));

    assertThat(send("/api/auth/session/refresh", token).getStatus()).isEqualTo(200);
    assertThat(send("/api/auth/session/logout", token).getStatus()).isEqualTo(204);

    verify(authService).refresh(token, 5, CSRF);
    verify(authService).logout(token);
  }

  private MockHttpServletResponse read(String path) throws Exception {
    String token = accessTokens.create(7, 70, Instant.now().plusSeconds(600)).token();
    return mvc.perform(get(path).header("Authorization", "Bearer " + token)).andReturn().getResponse();
  }

  @ParameterizedTest
  @ValueSource(strings = {"/api/users/me", "/api/auth/me"})
  void theCurrentUserIsTheOneOfTheSession(String path) throws Exception {
    when(tokenService.findSignedIn(new AccessTokens.Subject(7, 70)))
        .thenReturn(Optional.of(new CurrentUser(7L, UserRole.USER, 70L)));
    when(users.findById(7L)).thenReturn(Optional.of(User.builder().id(7L).email("alice@example.com")
        .passwordHash("hash").accountStatus(AccountStatus.ACTIVE).build()));

    var response = read(path);

    assertThat(response.getStatus()).isEqualTo(200);
    assertThat(response.getContentAsString())
        .isEqualTo("{\"id\":7,\"email\":\"alice@example.com\",\"role\":\"USER\",\"status\":null}");
  }

  @ParameterizedTest
  @ValueSource(strings = {"/api/users/me", "/api/auth/me"})
  void aGenuineTokenOfAnEndedSessionIsRefused(String path) throws Exception {
    when(tokenService.findSignedIn(any())).thenReturn(Optional.empty());

    assertThat(read(path).getStatus()).isEqualTo(401);
  }
}
