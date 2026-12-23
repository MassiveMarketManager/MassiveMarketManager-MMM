package com.massivemarketmanager.backend.limits;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.massivemarketmanager.backend.auth.AuthController;
import com.massivemarketmanager.backend.auth.AuthResponseDto;
import com.massivemarketmanager.backend.auth.AuthService;
import com.massivemarketmanager.backend.auth.TokenService;
import com.massivemarketmanager.backend.auth.VerificationService;
import com.massivemarketmanager.backend.config.SecurityConfig;
import com.massivemarketmanager.backend.config.TimeConfig;
import com.massivemarketmanager.backend.user.CurrentUserService;
import com.massivemarketmanager.backend.user.UserRepository;
import com.massivemarketmanager.backend.user.User;
import jakarta.servlet.http.Cookie;
import java.net.URI;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration;
import org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterAutoConfiguration;
import org.springframework.boot.security.autoconfigure.web.servlet.ServletWebSecurityAutoConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/** Which request counts for which limit, and what a refused one gets. New counters for every test. */
@WebMvcTest(controllers = AuthController.class)
@Import({SecurityConfig.class, KnownDevices.class, TimeConfig.class})
@TestPropertySource(properties = {"security.jwt.secret=dGhlIHNlY3JldCBvZiB0aGUgdGVzdHMsIDMyIGJ5dGVzIQ==",
    "app.auth.public-sign-up=open"}) // closed: SignUpByInvitationWebTest
@ImportAutoConfiguration({SecurityAutoConfiguration.class, ServletWebSecurityAutoConfiguration.class,
    SecurityFilterAutoConfiguration.class})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class LimitWebTest {

  private static final String SIGN_IN = "{\"email\":\"a@example.com\",\"password\":\"some password\"}";
  private static final String VERIFY = "{\"token\":\"t\",\"email\":\"a@example.com\",\"password\":\"vier Birnen im Schnee\"}";

  /** Time stands still: on a slow machine the limits would fill up again during a test. */
  @TestConfiguration
  static class StoppedTime {
    @Bean
    Limiter limiter(LimitProps props) {
      return new Limiter(props, () -> 0);
    }
  }

  private static final User OWNER = User.builder().id(1L).email("a@example.com").passwordHash("hash").build();

  @Autowired MockMvc mvc;
  @Autowired KnownDevices devices;
  @MockitoBean AuthService authService;
  @MockitoBean VerificationService verificationService;
  @MockitoBean TokenService tokenService;
  @MockitoBean CurrentUserService currentUserService;
  @MockitoBean UserRepository users;

  @BeforeEach
  void everybodySignsIn() throws Exception {
    when(authService.signIn(any(), any(), any())).thenReturn(
        new AuthService.SignIn(new AuthResponseDto("a", "r", "Bearer", 900, null), devices.cookie(OWNER)));
    when(verificationService.verify(any(), any(), any())).thenReturn(OWNER);
  }

  private MockHttpServletResponse send(String client, String path, String body) throws Exception {
    return send(client, path, body, null);
  }

  private MockHttpServletResponse send(String client, String path, String body, String device) throws Exception {
    var result = mvc.perform(post(URI.create(path)).with(request -> {
      request.setRemoteAddr(client);
      if (device != null) {
        request.setCookies(new Cookie(KnownDevices.COOKIE, device));
      }
      return request;
    }).contentType(MediaType.APPLICATION_JSON).content(body)).andReturn();
    if (result.getRequest().isAsyncStarted()) {
      result = mvc.perform(asyncDispatch(result)).andReturn();
    }
    return result.getResponse();
  }

  /** How many of the requests got through before the first 429. */
  private int untilRefused(String client, String path, String body) throws Exception {
    for (int i = 0; i < 400; i++) {
      if (send(client, path, body).getStatus() == 429) {
        return i;
      }
    }
    return -1;
  }

  @Test
  void aRefusedSignInSaysHowLongToWaitAndNothingElse() throws Exception {
    assertThat(untilRefused("203.0.113.1", "/api/auth/sign-in", SIGN_IN)).isEqualTo(20);

    var refused = send("203.0.113.1", "/api/auth/sign-in", SIGN_IN);
    assertThat(refused.getContentAsString()).isEqualTo("{\"error\":\"TOO_MANY_ATTEMPTS\"}");
    assertThat(refused.getHeader("Retry-After")).isEqualTo("12");
    assertThat(refused.getHeader("Cache-Control")).isEqualTo("no-store");
    verify(authService, times(20)).signIn(any(), any(), any());
    assertThat(send("203.0.113.2", "/api/auth/sign-in", SIGN_IN).getStatus()).isEqualTo(200);
  }

  /** A path compared as text would let these through. */
  @Test
  void otherSpellingsOfThePathCountForTheSameLimit() throws Exception {
    assertThat(untilRefused("203.0.113.1", "/api/auth/%73ign-in", SIGN_IN)).isEqualTo(20);
    assertThat(send("203.0.113.1", "/api/auth/sign%2Din", SIGN_IN).getStatus()).isEqualTo(429);
    assertThat(send("203.0.113.1", "/api/auth/sign-in", SIGN_IN).getStatus()).isEqualTo(429);
  }

  /** Counted before the body is read: nonsense costs the sender as much as a real attempt. */
  @Test
  void unreadableRequestsCountToo() throws Exception {
    assertThat(untilRefused("203.0.113.1", "/api/auth/sign-in", "{nonsense")).isEqualTo(20);
  }

  @Test
  void everyPublicEndpointHasItsLimit() throws Exception {
    assertThat(untilRefused("203.0.113.1", "/api/auth/verify", VERIFY)).isEqualTo(10);
    assertThat(send("203.0.113.1", "/api/auth/verify/check", "{\"token\":\"t\"}").getStatus()).isEqualTo(429);
    assertThat(untilRefused("203.0.113.1", "/api/auth/refresh", "{\"refreshToken\":\"r\"}")).isEqualTo(60);
    assertThat(send("203.0.113.1", "/api/auth/logout", "{\"refreshToken\":\"r\"}").getStatus()).isEqualTo(429);
  }

  /** Answered asynchronously: the second pass through Spring MVC must not count again. */
  @Test
  void aSignUpCountsOnce() throws Exception {
    assertThat(untilRefused("203.0.113.1", "/api/auth/sign-up", "{\"email\":\"a@example.com\"}")).isEqualTo(5);
  }

  @Test
  void whenTheOverallNumberIsUsedUpSignUpIsClosedForEveryone() throws Exception {
    for (int i = 0; i < 20; i++) {
      assertThat(send("203.0.113." + i, "/api/auth/sign-up", "{\"email\":\"u" + i + "@example.com\"}").getStatus()).isEqualTo(202);
    }

    var closed = send("198.51.100.1", "/api/auth/sign-up", "{\"email\":\"next@example.com\"}");
    assertThat(closed.getStatus()).isEqualTo(503);
    assertThat(closed.getContentAsString()).isEqualTo("{\"error\":\"SIGN_UP_CLOSED\"}");
    assertThat(closed.getHeader("Retry-After")).isNotNull();
    verify(authService, times(20)).register(any());
    assertThat(send("198.51.100.1", "/api/auth/sign-in", SIGN_IN).getStatus()).isEqualTo(200);
  }

  @Test
  void allRequestsTogetherAreLimitedWhateverThePath() throws Exception {
    int allowed = 0;
    for (int i = 0; i < 320; i++) {
      int status = mvc.perform(get(URI.create(i % 2 == 0 ? "/api/no/such/" + i : "/api/users/me")).with(request -> {
        request.setRemoteAddr("203.0.113.1");
        return request;
      })).andReturn().getResponse().getStatus();
      allowed += status == 429 ? 0 : 1;
    }
    assertThat(allowed).isEqualTo(300);
  }

  /** D10 end to end: whatever a neighbour behind the same address sends, the owner's device gets in. */
  @Test
  void aKnownDeviceGetsInWhenItsAddressHasNothingLeft() throws Exception {
    String device = send("203.0.113.1", "/api/auth/sign-in", SIGN_IN).getCookie(KnownDevices.COOKIE).getValue();
    for (int i = 0; i < 400; i++) {
      send("203.0.113.1", "/api/auth/sign-in", "");
    }
    assertThat(send("203.0.113.1", "/api/auth/sign-in", SIGN_IN).getStatus()).isEqualTo(429);

    for (int i = 0; i < 10; i++) {
      assertThat(send("203.0.113.1", "/api/auth/sign-in", SIGN_IN, device).getStatus()).isEqualTo(200);
    }
    assertThat(send("203.0.113.1", "/api/auth/sign-in", SIGN_IN, device).getStatus()).isEqualTo(429); // its own limit
  }

  /** The cookie of an attacker's own account must not lift any other limit. */
  @Test
  void aDeviceCookieHelpsOnlyAtSignIn() throws Exception {
    String device = devices.issue(OWNER);
    int accepted = 0;
    for (int i = 0; i < 9; i++) {
      accepted += send("203.0.113.1", "/api/auth/sign-up", "{\"email\":\"a@example.com\"}", device).getStatus() == 202 ? 1 : 0;
    }
    assertThat(accepted).isEqualTo(5);

    for (int i = 0; i < 300; i++) {
      send("203.0.113.1", "/api/auth/logout", "{}");
    }
    assertThat(send("203.0.113.1", "/api/no/such/path", "{}", device).getStatus()).isEqualTo(429);
  }

  /** So the first sign-in after the confirmation is safe from neighbours as well. */
  @Test
  void confirmingTheAddressMakesTheDeviceKnown() throws Exception {
    String device = send("203.0.113.1", "/api/auth/verify", VERIFY).getCookie(KnownDevices.COOKIE).getValue();
    assertThat(devices.isFor(devices.read(device), "a@example.com")).isTrue();
  }
}
