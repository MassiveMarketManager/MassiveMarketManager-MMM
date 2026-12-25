package com.massivemarketmanager.backend.limits;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.massivemarketmanager.backend.auth.AccessTokens;
import com.massivemarketmanager.backend.auth.AuthController;
import com.massivemarketmanager.backend.auth.AuthResponseDto;
import com.massivemarketmanager.backend.auth.AuthService;
import com.massivemarketmanager.backend.auth.TokenService;
import com.massivemarketmanager.backend.auth.VerificationService;
import com.massivemarketmanager.backend.config.SecurityConfig;
import com.massivemarketmanager.backend.config.TimeConfig;
import com.massivemarketmanager.backend.user.AccountStatus;
import com.massivemarketmanager.backend.user.CurrentUser;
import com.massivemarketmanager.backend.user.CurrentUserService;
import com.massivemarketmanager.backend.user.User;
import jakarta.servlet.http.Cookie;
import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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
@Import({SecurityConfig.class, KnownDevices.class, AccessTokens.class, TimeConfig.class})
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

  private static final User OWNER = User.builder().id(1L).email("a@example.com").passwordHash("hash")
      .accountStatus(AccountStatus.ACTIVE).build();
  private static final User NEIGHBOUR = User.builder().id(2L).email("b@example.com").passwordHash("hash")
      .accountStatus(AccountStatus.ACTIVE).build();
  private static final long SESSION = 10;

  @Autowired MockMvc mvc;
  @Autowired KnownDevices devices;
  @Autowired AccessTokens tokens;
  @MockitoBean AuthService authService;
  @MockitoBean VerificationService verificationService;
  @MockitoBean CurrentUserService currentUserService;
  @MockitoBean TokenService tokenService;

  @BeforeEach
  void everybodySignsIn() throws Exception {
    when(authService.signIn(any(), any(), any())).thenReturn(
        new AuthService.SignIn(new AuthResponseDto("a", "r", "Bearer", 900, null), devices.cookie(OWNER)));
    when(verificationService.verify(any(), any(), any())).thenReturn(OWNER);
    for (User user : List.of(OWNER, NEIGHBOUR)) {
      when(tokenService.findSignedIn(new AccessTokens.Subject(user.getId(), SESSION)))
          .thenReturn(Optional.of(new CurrentUser(user.getId(), user.getRole(), SESSION)));
    }
  }

  private String tokenOf(User user) {
    return tokenOf(user, tokens);
  }

  private static String tokenOf(User user, AccessTokens tokens) {
    return tokens.create(user.getId(), SESSION, Instant.now().plusSeconds(3600)).token();
  }

  private MockHttpServletResponse send(String client, String path, String body) throws Exception {
    return send(client, path, body, null);
  }

  private MockHttpServletResponse send(String client, String path, String body, String device) throws Exception {
    return send(client, path, body, device, null);
  }

  private MockHttpServletResponse send(String client, String path, String body, String device, String token)
      throws Exception {
    var result = mvc.perform(post(URI.create(path)).with(request -> {
      request.setRemoteAddr(client);
      if (device != null) {
        request.setCookies(new Cookie(KnownDevices.COOKIE, device));
      }
      if (token != null) {
        request.addHeader("Authorization", "Bearer " + token);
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

  private static final String ME = "/api/auth/me";
  private static final String LOGOUT = "{\"refreshToken\":\"r\"}";

  /** @param token null for a request without one */
  private MockHttpServletResponse read(String client, String path, String token) throws Exception {
    return mvc.perform(get(URI.create(path)).with(request -> {
      request.setRemoteAddr(client);
      if (token != null) {
        request.addHeader("Authorization", "Bearer " + token);
      }
      return request;
    })).andReturn().getResponse();
  }

  /** How many of 400 requests are not refused with 429. */
  private int served(String client, String path, String token) throws Exception {
    int served = 0;
    for (int i = 0; i < 400; i++) {
      served += read(client, path, token).getStatus() == 429 ? 0 : 1;
    }
    return served;
  }

  /** An office or a mobile network: what others there send must not stop somebody who is signed in. */
  @Test
  void aSignedInUserIsServedWhenTheAddressHasNothingLeft() throws Exception {
    assertThat(served("203.0.113.1", "/api/no/such/path", null)).isEqualTo(300);
    assertThat(read("203.0.113.1", ME, null).getStatus()).isEqualTo(429);

    assertThat(read("203.0.113.1", ME, tokenOf(OWNER)).getStatus()).isEqualTo(200);
  }

  /** The account pays for everything outside the auth endpoints, not only for {@link #ME}. */
  @Test
  void theAccountPaysForOtherPathsToo() throws Exception {
    String token = tokenOf(OWNER);
    served("203.0.113.1", "/api/no/such/path", null);
    assertThat(read("203.0.113.1", "/api/users/me", null).getStatus()).as("the address").isEqualTo(429);

    assertThat(served("203.0.113.1", "/api/users/me", token)).isEqualTo(300);
    assertThat(read("198.51.100.1", "/api/users/me", token).getStatus()).as("an unused address").isEqualTo(429);
  }

  @Test
  void allTokensOfAnAccountShareOneLimitOnEveryAddress() throws Exception {
    String first = tokenOf(OWNER);
    String second = tokenOf(OWNER);
    int served = 0;
    for (int i = 0; i < 400; i++) {
      served += read("203.0.113." + i % 8, ME, i % 2 == 0 ? first : second).getStatus() == 200 ? 1 : 0;
    }
    assertThat(served).isEqualTo(300);

    clearInvocations(tokenService);
    var refused = read("198.51.100.1", ME, first); // an address nobody has used: it does not pay instead
    assertThat(refused.getStatus()).isEqualTo(429);
    assertThat(refused.getContentAsString()).isEqualTo("{\"error\":\"TOO_MANY_ATTEMPTS\"}");
    assertThat(refused.getHeader("Retry-After")).isEqualTo("1");
    verifyNoInteractions(tokenService); // token and limit are checked without the database

    assertThat(read("203.0.113.1", ME, tokenOf(NEIGHBOUR)).getStatus()).isEqualTo(200);
    assertThat(served("203.0.113.1", "/api/no/such/path", null)).as("the address has paid nothing").isEqualTo(300);
  }

  /** Otherwise a made-up token would be a way around the limit of the address. */
  @Test
  void aTokenThatIsNotValidCountsForTheAddress() throws Exception {
    String secret = "dGhlIHNlY3JldCBvZiB0aGUgdGVzdHMsIDMyIGJ5dGVzIQ==";
    var forged = tokenOf(OWNER,
        new AccessTokens("YW5vdGhlciBzZWNyZXQgb2YgdGhlIHRlc3RzLCAzMiBieXRlcw==", "mmm", 900, Clock.systemUTC()));
    var expired = tokenOf(OWNER, new AccessTokens(secret, "mmm", -1, Clock.systemUTC()));
    var otherIssuer = tokenOf(OWNER, new AccessTokens(secret, "someone-else", 900, Clock.systemUTC()));
    var overlong = tokenOf(OWNER) + "a".repeat(1024);

    // "crit":[null] in the header: jjwt 0.13.0 throws a ClassCastException, and no limit has counted yet
    var strange = "eyJhbGciOiJIUzI1NiIsInAycyI6eyJrdHkiOiJFQyJ9LCJ4NXQiOiIiLCJjcml0IjpbbnVsbF19.eyJzdWIiOjF9.e30";

    int client = 1;
    var invalid = Map.of("forged", forged, "expired", expired, "other issuer", otherIssuer, "overlong", overlong,
        "strange", strange, "nonsense", "nonsense", "empty", "");
    for (var token : invalid.entrySet()) {
      assertThat(served("203.0.113." + client++, "/api/no/such/path", token.getValue())).as(token.getKey()).isEqualTo(300);
    }
    assertThat(served("203.0.113.1", ME, tokenOf(OWNER))).as("the account has paid nothing").isEqualTo(300);
  }

  /** Somebody with an account of their own must not get more attempts on others. */
  @Test
  void anAccessTokenDoesNotLiftTheLimitsOfTheAuthEndpoints() throws Exception {
    String token = tokenOf(NEIGHBOUR);
    var limits = Map.of("sign-in", 20, "verify", 10, "sign-up", 5, "refresh", 60);
    var bodies = Map.of("sign-in", SIGN_IN, "verify", VERIFY, "sign-up", "{\"email\":\"a@example.com\"}",
        "refresh", LOGOUT);
    int client = 1;
    for (String prefix : List.of("/api/auth/", "/api/%61uth/")) { // the filter recognises only the first
      for (var limit : limits.entrySet()) {
        String address = "203.0.113." + client++;
        String path = prefix + limit.getKey();
        int allowed = 0;
        for (int i = 0; i < 70; i++) {
          allowed += send(address, path, bodies.get(limit.getKey()), null, token).getStatus() == 429 ? 0 : 1;
        }
        assertThat(allowed).as(path).isEqualTo(limit.getValue());
      }
    }
  }

  /** The overall limit of the address applies to them as well, whatever the spelling. */
  @Test
  void theAuthEndpointsNeedSomethingLeftOfTheAddress() throws Exception {
    String token = tokenOf(OWNER);
    served("203.0.113.1", "/api/no/such/path", null);

    for (String prefix : List.of("/api/auth/", "/api/%61uth/")) {
      assertThat(send("203.0.113.1", prefix + "sign-in", SIGN_IN, null, token).getStatus()).as(prefix).isEqualTo(429);
      assertThat(send("203.0.113.1", prefix + "logout", LOGOUT, null, token).getStatus()).as(prefix).isEqualTo(429);
      assertThat(send("203.0.113.1", prefix + "verify/check", "{\"token\":\"t\"}", null, token).getStatus())
          .as(prefix).isEqualTo(429);
    }
    verify(authService, never()).signIn(any(), any(), any());
    assertThat(send("203.0.113.2", "/api/%61uth/sign-in", SIGN_IN, null, token).getStatus()).as("control").isEqualTo(200);
  }

  /** Whoever has stolen an access token can use up the limit, but not keep the owner from signing out. */
  @Test
  void signingOutAndInWorksWhenTheAccountHasNothingLeft() throws Exception {
    String token = tokenOf(OWNER);
    assertThat(served("198.51.100.1", ME, token)).isEqualTo(300);

    assertThat(send("203.0.113.1", "/api/auth/logout", LOGOUT, null, token).getStatus()).isEqualTo(204);
    assertThat(send("203.0.113.1", "/api/auth/sign-in", SIGN_IN, null, token).getStatus()).isEqualTo(200);
  }

  /** So the first sign-in after the confirmation is safe from neighbours as well. */
  @Test
  void confirmingTheAddressMakesTheDeviceKnown() throws Exception {
    String device = send("203.0.113.1", "/api/auth/verify", VERIFY).getCookie(KnownDevices.COOKIE).getValue();
    assertThat(devices.isFor(devices.read(device), "a@example.com")).isTrue();
  }
}
