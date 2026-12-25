package com.massivemarketmanager.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.massivemarketmanager.backend.config.SecurityConfig;
import com.massivemarketmanager.backend.limits.KnownDevices;
import com.massivemarketmanager.backend.limits.Limiter;
import com.massivemarketmanager.backend.limits.MutableClock;
import com.massivemarketmanager.backend.limits.SignInGuard;
import com.massivemarketmanager.backend.user.AccountStatus;
import com.massivemarketmanager.backend.user.CurrentUserService;
import com.massivemarketmanager.backend.user.User;
import com.massivemarketmanager.backend.user.UserMapperImpl;
import com.massivemarketmanager.backend.user.UserRepository;
import jakarta.servlet.http.Cookie;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration;
import org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterAutoConfiguration;
import org.springframework.boot.security.autoconfigure.web.servlet.ServletWebSecurityAutoConfiguration;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.event.EventListener;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionOperations;

/**
 * The cookies of a session (#103) and what protects the endpoints that read them, through all filters, the
 * controller and the services. Only the database is replaced: it knows one session of one user.
 */
@WebMvcTest(controllers = AuthController.class)
@Import({SecurityConfig.class, KnownDevices.class, AccessTokens.class, RefreshTokenSigner.class, Limiter.class,
    SignInGuard.class, AuthService.class, TokenServiceImpl.class, UserMapperImpl.class, SessionCookieWebTest.Parts.class})
@TestPropertySource(locations = "file:src/main/resources/application.properties",
    properties = {"security.jwt.secret=" + SessionCookieWebTest.SECRET,
        "app.limits.session-refresh.burst=1000", "app.limits.session-refresh.refill=1000", "app.limits.session-refresh.per=1m",
        "app.limits.account-refresh.burst=1000", "app.limits.account-refresh.refill=1000", "app.limits.account-refresh.per=1m"})
@ImportAutoConfiguration({SecurityAutoConfiguration.class, ServletWebSecurityAutoConfiguration.class,
    SecurityFilterAutoConfiguration.class})
@ExtendWith(OutputCaptureExtension.class)
class SessionCookieWebTest {

  static final String SECRET = "dGhlIHNlY3JldCBvZiB0aGUgdGVzdHMsIDMyIGJ5dGVzIQ==";
  private static final String REFRESH = "/api/auth/session/refresh";
  private static final String LOGOUT = "/api/auth/session/logout";
  private static final String SIGN_IN = "/api/auth/sign-in";
  private static final String CREDENTIALS = "{\"email\":\"alice@example.com\",\"password\":\"right password\"}";
  private static final String IDLE = "{\"inactiveSeconds\":0}";
  private static final String CSRF = SecureTokens.generate();

  /** Fails like the listener of #171 will if the event cannot be stored. */
  static class FailingListener {
    boolean fails;
    boolean insideTransaction;
    @Autowired Transactions transactions;

    @EventListener
    void on(RefreshTokenReused event) {
      insideTransaction = transactions.open;
      if (fails) {
        throw new IllegalStateException("not stored");
      }
    }
  }

  static class Transactions implements TransactionOperations {
    boolean open;

    @Override
    public <T> T execute(TransactionCallback<T> action) {
      open = true;
      try {
        return TransactionOperations.withoutTransaction().execute(action);
      } finally {
        open = false;
      }
    }
  }

  @TestConfiguration
  static class Parts {
    @Bean
    MutableClock clock() {
      return new MutableClock();
    }

    @Bean
    Transactions transactions() {
      return new Transactions();
    }

    @Bean
    FailingListener listener() {
      return new FailingListener();
    }

    @Bean
    PasswordEncoder encoder() {
      return new BCryptPasswordEncoder(4);
    }
  }

  @Autowired MockMvc mvc;
  @Autowired MutableClock clock;
  @Autowired RefreshTokenSigner signer;
  @Autowired AccessTokens accessTokens;
  @Autowired KnownDevices devices;
  @Autowired PasswordEncoder encoder;
  @Autowired FailingListener listener;

  @MockitoBean UserRepository users;
  @MockitoBean SessionRepository sessions;
  @MockitoBean RefreshTokenRepository refreshTokens;
  @MockitoBean VerificationService verificationService;
  @MockitoBean CurrentUserService currentUserService;
  @MockitoBean AuthMailOutbox mails;

  private User alice;
  private Session session;
  private String token;

  @BeforeEach
  void aliceIsSignedIn() {
    listener.fails = false;
    alice = User.builder().id(7L).email("alice@example.com").passwordHash(encoder.encode("right password"))
        .accountStatus(AccountStatus.ACTIVE).build();
    session = new Session(alice, clock.instant(), clock.instant().plus(Duration.ofHours(4)));
    ReflectionTestUtils.setField(session, "id", 70L);
    token = signer.issue(70, 7, session.getExpiresAt());

    when(users.findByEmail("alice@example.com")).thenReturn(Optional.of(alice));
    when(users.lockForSignIn(eq(7L), anyString())).thenReturn(Optional.of(7L));
    when(sessions.save(any())).thenAnswer(inv -> {
      Session saved = inv.getArgument(0);
      ReflectionTestUtils.setField(saved, "id", 71L);
      return saved;
    });
    String hash = SecureTokens.sha256Hex(token);
    when(refreshTokens.exchange(eq(hash), any(), any())).thenReturn(1);
    when(sessions.recordActivity(eq(hash), any(), any(), any())).thenAnswer(inv -> {
      ReflectionTestUtils.setField(session, "lastActivityAt", inv.getArgument(1));
      return 1;
    });
    when(refreshTokens.findSession(hash)).thenReturn(Optional.of(session));
    when(refreshTokens.findUserOfLiveSession(eq(hash), any(), any())).thenReturn(Optional.of(7L));
    when(sessions.endAll(eq(7L), any())).thenReturn(1);
  }

  // ----- helpers -----

  private static MockHttpServletRequestBuilder json(String path, String body) {
    return post(URI.create(path)).contentType(MediaType.APPLICATION_JSON).content(body);
  }

  private static Cookie refreshCookie(String value) {
    return new Cookie(SessionCookies.REFRESH, value);
  }

  private static Cookie csrfCookie(String value) {
    return new Cookie(SessionCookies.CSRF, value);
  }

  /** With a CSRF cookie and the same value in the header. */
  private static MockHttpServletRequestBuilder withCsrf(MockHttpServletRequestBuilder request) {
    return request.cookie(csrfCookie(CSRF)).header(CsrfCookie.HEADER, CSRF);
  }

  /** Also checks what holds for every answer: it is not cached, and there is no session on the server. */
  private MockHttpServletResponse send(MockHttpServletRequestBuilder request) throws Exception {
    var result = mvc.perform(request).andReturn();
    assertThat(result.getResponse().getHeader("Cache-Control")).contains("no-store");
    assertThat(result.getRequest().getSession(false)).isNull();
    return result.getResponse();
  }

  private MockHttpServletResponse refresh(String refreshToken) throws Exception {
    return send(withCsrf(json(REFRESH, IDLE)).cookie(refreshCookie(refreshToken)));
  }

  private MockHttpServletResponse signOut(String refreshToken) throws Exception {
    return send(withCsrf(post(LOGOUT)).cookie(refreshCookie(refreshToken)));
  }

  /** Every Set-Cookie header, with the value and the date replaced. */
  private static List<String> attributes(MockHttpServletResponse response) {
    return response.getHeaders("Set-Cookie").stream()
        .map(c -> c.replaceFirst("^([^=]+)=[^;]+", "$1=V").replaceFirst("; Expires=[^;]+", "")).toList();
  }

  private static String[] sessionCookies(String value, long maxAge) {
    return new String[] {
        "__Secure-mmm_refresh=" + value + "; Path=/api/auth/session; Max-Age=" + maxAge + "; Secure; HttpOnly; SameSite=Strict",
        "__Host-mmm_csrf=" + value + "; Path=/; Max-Age=" + maxAge + "; Secure; SameSite=Strict"};
  }

  private static String valueOf(MockHttpServletResponse response, String cookie) {
    return response.getCookie(cookie).getValue();
  }

  private void verifyNothingWasAsked() {
    verifyNoInteractions(refreshTokens, sessions);
  }

  // ----- cookies -----

  @Test
  void signingInSetsBothCookiesAndTheBodyHoldsNoRefreshToken() throws Exception {
    var response = send(json(SIGN_IN, CREDENTIALS));

    assertThat(response.getStatus()).isEqualTo(200);
    assertThat(attributes(response)).hasSize(3).contains(sessionCookies("V", 14_400));
    String refreshToken = valueOf(response, SessionCookies.REFRESH);
    assertThat(signer.read(refreshToken)).contains(new RefreshTokenSigner.Genuine(71, 7, refreshToken));
    verify(refreshTokens).save(argThat(
        stored -> stored.getTokenHash().equals(SecureTokens.sha256Hex(refreshToken))));
    assertThat(response.getContentAsString()).doesNotContain(refreshToken, "refreshToken")
        .contains("\"accessToken\":\"", "\"expiresIn\":900,\"sessionEndsIn\":14400,\"inactiveAfter\":3600");

    var again = send(json(SIGN_IN, CREDENTIALS));
    assertThat(valueOf(again, SessionCookies.CSRF)).hasSize(43).isNotEqualTo(valueOf(response, SessionCookies.CSRF));
  }

  @Test
  void refreshingReplacesTheRefreshTokenAndKeepsTheCsrfToken() throws Exception {
    var response = refresh(token);

    assertThat(response.getStatus()).isEqualTo(200);
    assertThat(attributes(response)).containsExactly(sessionCookies("V", 14_400));
    String next = valueOf(response, SessionCookies.REFRESH);
    assertThat(next).isNotEqualTo(token);
    assertThat(signer.read(next)).contains(new RefreshTokenSigner.Genuine(70, 7, next));
    assertThat(valueOf(response, SessionCookies.CSRF)).isEqualTo(CSRF);
    assertThat(response.getContentAsString()).doesNotContain(next, "refreshToken").contains("\"sessionEndsIn\":14400");
  }

  /** The browser has to keep the old token, or a stolen one would not be noticed (SessionCookies). */
  @Test
  void reportedInactivityShortensTheTokensOnlyTheEndOfTheSessionAlsoTheCookies() throws Exception {
    var idle = send(withCsrf(json(REFRESH, "{\"inactiveSeconds\":3000}")).cookie(refreshCookie(token)));
    assertThat(attributes(idle)).containsExactly(sessionCookies("V", 14_400));
    assertThat(idle.getContentAsString()).contains("\"expiresIn\":600,\"sessionEndsIn\":14400,");
    verifyStoredTokenEndsAt(clock.instant().plusSeconds(600));

    clock.advance(Duration.ofMinutes(235));
    var atTheEnd = refresh(token);
    assertThat(attributes(atTheEnd)).containsExactly(sessionCookies("V", 300));
    assertThat(atTheEnd.getContentAsString()).contains("\"expiresIn\":300,\"sessionEndsIn\":300,");
    verifyStoredTokenEndsAt(session.getExpiresAt());
  }

  private void verifyStoredTokenEndsAt(Instant end) {
    verify(refreshTokens).save(argThat(stored -> stored.getExpiresAt().equals(end)));
  }

  /** The same name, path and attributes, or the browser would keep them. */
  @Test
  void signingOutEndsTheSessionsAndDeletesBothCookies() throws Exception {
    var response = signOut(token);

    assertThat(response.getStatus()).isEqualTo(204);
    assertThat(attributes(response)).containsExactly(sessionCookies("", 0));
    verify(sessions).endAll(eq(7L), any());
  }

  /** Spring writes a CSRF cookie by itself in some places, and deletes it at its own /logout. */
  @Test
  void noOtherAnswerSetsOrDeletesACookie() throws Exception {
    for (var request : List.of(get("/api/auth/me"), get("/api/no/such/path"), post("/logout"),
        json("/api/auth/verify/check", "{\"token\":\"t\"}"), json(REFRESH, IDLE), post(LOGOUT),
        json(SIGN_IN, "{\"email\":\"alice@example.com\",\"password\":\"wrong password\"}"))) {
      var response = send(request.cookie(csrfCookie(CSRF)));
      assertThat(response.getHeaders("Set-Cookie")).as("status %d", response.getStatus()).isEmpty();
    }
  }

  // ----- which refresh tokens work -----

  @Test
  void aGenuineTokenTheDatabaseDoesNotKnowIsRefused() throws Exception {
    var response = refresh(signer.issue(70, 7, session.getExpiresAt()));

    assertThat(response.getStatus()).isEqualTo(401);
    assertThat(response.getHeaders("Set-Cookie")).isEmpty();
    verify(refreshTokens).exchange(any(), any(), any());
  }

  /** Refused without asking the database. Signing out is no error, but ends nothing. */
  @Test
  void aCookieThatIsNotGenuineIsLikeNone() throws Exception {
    String forged = forged();
    var notGenuine = List.<Cookie[]>of(
        new Cookie[] {},
        new Cookie[] {refreshCookie(forged)},
        new Cookie[] {refreshCookie("")},
        new Cookie[] {refreshCookie(forged), refreshCookie("%%%")},
        new Cookie[] {refreshCookie(signer.issue(70, 7, clock.instant()))},
        new Cookie[] {refreshCookie(accessTokens.create(7, 70, session.getExpiresAt()).token())},
        new Cookie[] {refreshCookie(devices.cookie(alice).getValue())},
        new Cookie[] {new Cookie("mmm_refresh", token)});
    for (int i = 0; i < notGenuine.size(); i++) {
      var cookies = new ArrayList<>(List.of(notGenuine.get(i)));
      cookies.add(csrfCookie(CSRF));
      var refresh = send(json(REFRESH, IDLE).cookie(cookies.toArray(Cookie[]::new)).header(CsrfCookie.HEADER, CSRF));
      assertThat(refresh.getStatus()).as("refresh %d", i).isEqualTo(401);
      assertThat(refresh.getHeaders("Set-Cookie")).as("refresh %d", i).isEmpty();
      var logout = send(post(LOGOUT).cookie(cookies.toArray(Cookie[]::new)).header(CsrfCookie.HEADER, CSRF));
      assertThat(logout.getStatus()).as("logout %d", i).isEqualTo(204);
      assertThat(attributes(logout)).as("logout %d", i).containsExactly(sessionCookies("", 0));
    }
    verifyNothingWasAsked();
  }

  private String forged() {
    return new RefreshTokenSigner("YW5vdGhlciBzZWNyZXQgb2YgdGhlIHRlc3RzLCAzMiBieXRlcw==", clock)
        .issue(70, 7, session.getExpiresAt());
  }

  /** Nobody knows which cookie is ours: refreshing is refused. But 204 must not hide a session that lives on. */
  @Test
  void withTwoCookiesRefreshingIsRefusedAndSigningOutStillEndsTheSessions() throws Exception {
    String unknown = signer.issue(70, 7, session.getExpiresAt()); // genuine, but not in the database
    for (var values : List.of(List.of(token, token), List.of(forged(), token), List.of(token, forged()),
        List.of(unknown, token))) {
      Cookie[] cookies = values.stream().map(SessionCookieWebTest::refreshCookie).toArray(Cookie[]::new);
      var refresh = send(withCsrf(json(REFRESH, IDLE)).cookie(cookies));
      assertThat(refresh.getStatus()).isEqualTo(401);
      assertThat(refresh.getHeaders("Set-Cookie")).isEmpty();
      verifyNothingWasAsked();

      var logout = send(withCsrf(post(LOGOUT)).cookie(cookies));
      assertThat(logout.getStatus()).isEqualTo(204);
      assertThat(attributes(logout)).containsExactly(sessionCookies("", 0));
      verify(sessions).endAll(eq(7L), any()); // once, also for the same cookie twice
      clearInvocations(refreshTokens, sessions);
    }
  }

  @Test
  void signingOutEndsTheSessionsOfEveryGenuineCookie() throws Exception {
    String bobs = signer.issue(80, 8, session.getExpiresAt());
    when(refreshTokens.findUserOfLiveSession(eq(SecureTokens.sha256Hex(bobs)), any(), any())).thenReturn(Optional.of(8L));
    when(sessions.endAll(eq(8L), any())).thenReturn(1);

    var response = send(withCsrf(post(LOGOUT)).cookie(refreshCookie(token), refreshCookie(bobs)));

    assertThat(response.getStatus()).isEqualTo(204);
    verify(sessions).endAll(eq(7L), any());
    verify(sessions).endAll(eq(8L), any());
  }

  /** The limit filter recognises only one spelling; Spring MVC serves these as well. */
  @ParameterizedTest
  @ValueSource(strings = {"/api/auth/session/log%6Fut", "/api/%61uth/session/logout"})
  void signingOutWorksHoweverThePathIsSpelled(String path) throws Exception {
    var response = send(withCsrf(post(URI.create(path))).cookie(refreshCookie(token)));

    assertThat(response.getStatus()).isEqualTo(204);
    assertThat(attributes(response)).containsExactly(sessionCookies("", 0));
    verify(sessions).endAll(eq(7L), any());
  }

  /** The limit of refreshes; for the one of all requests see LimitWebTest. */
  @ParameterizedTest
  @ValueSource(strings = {REFRESH, LOGOUT})
  void tooManyRequestsLeaveTheCookiesAsTheyAre(String path) throws Exception {
    int refused = 0;
    for (int i = 0; i < 100; i++) {
      var response = send(withCsrf(json(path, IDLE)).with(request -> {
        request.setRemoteAddr(path.equals(REFRESH) ? "203.0.113.1" : "203.0.113.2"); // not the one of the other tests
        return request;
      }));
      if (response.getStatus() == 429) {
        refused++;
        assertThat(response.getHeaders("Set-Cookie")).isEmpty();
      }
    }
    assertThat(refused).isPositive();
  }

  @Test
  void aRefreshTokenAnywhereElseThanInTheCookieIsIgnored() throws Exception {
    for (var request : List.of(
        json(REFRESH, "{\"inactiveSeconds\":0,\"refreshToken\":\"" + token + "\"}"),
        json(REFRESH + "?refreshToken=" + token + "&" + SessionCookies.REFRESH + "=" + token, IDLE),
        json(REFRESH, IDLE).header(SessionCookies.REFRESH, token).header("X-Refresh-Token", token),
        json(REFRESH, IDLE).header("Authorization", "Bearer " + token))) {
      assertThat(send(withCsrf(request)).getStatus()).isEqualTo(401);
    }
    verifyNothingWasAsked();
    // The other way round: a refresh token is no access token.
    assertThat(send(get("/api/auth/me").header("Authorization", "Bearer " + token)).getStatus()).isEqualTo(401);
    verifyNothingWasAsked();
  }

  @ParameterizedTest
  @ValueSource(strings = {"{}", "{\"inactiveSeconds\":null}", "{\"inactiveSeconds\":-1}", "{\"inactiveSeconds\":1.5}",
      "{\"inactiveSeconds\":\"5\"}", "{\"inactiveSeconds\":\"\"}", "{\"inactiveSeconds\":true}", "{\"inactiveSeconds\":[5]}",
      "{\"inactiveSeconds\":3601}", "{\"inactiveSeconds\":99999999999999999999}", "{\"inactiveSeconds\":", "null", ""})
  void theInactiveSecondsMustBeAWholeNumberUpToAnHour(String body) throws Exception {
    var response = send(withCsrf(json(REFRESH, body)).cookie(refreshCookie(token)));

    assertThat(response.getStatus()).isEqualTo(400);
    assertThat(response.getHeaders("Set-Cookie")).isEmpty();
    verifyNothingWasAsked();
  }

  /** The listener runs after the commit, and its failure is nobody's business but the log's. */
  @Test
  void aFailingListenerChangesNeitherTheAnswerNorTheEndOfTheSessions(CapturedOutput output) throws Exception {
    listener.fails = true;
    when(refreshTokens.exchange(any(), any(), any())).thenReturn(0);
    when(refreshTokens.findExchangedAt(any(), any(), any())).thenReturn(Optional.of(clock.instant().minusSeconds(60)));

    var response = refresh(token);

    assertThat(response.getStatus()).isEqualTo(401);
    assertThat(response.getContentAsString()).isEqualTo("{\"error\":\"INVALID_REFRESH_TOKEN\"}");
    verify(sessions).endAll(eq(7L), any());
    assertThat(listener.insideTransaction).isFalse();
    assertThat(output.getAll()).contains("The event about the refresh token of user id 7 was not handled")
        .doesNotContain(token, SecureTokens.sha256Hex(token));
  }

  // ----- CSRF -----

  /** Also with a genuine refresh cookie: SameSite is not the only protection. */
  @ParameterizedTest
  @ValueSource(strings = {REFRESH, LOGOUT})
  void withoutTheMatchingCsrfHeaderNothingHappens(String path) throws Exception {
    String other = SecureTokens.generate();
    var refused = List.of(
        json(path, IDLE).cookie(csrfCookie(CSRF)),
        json(path, IDLE).header(CsrfCookie.HEADER, CSRF),
        json(path, IDLE).cookie(csrfCookie(CSRF)).header(CsrfCookie.HEADER, other),
        json(path, IDLE).cookie(csrfCookie("")).header(CsrfCookie.HEADER, ""),
        json(path, IDLE).cookie(csrfCookie("x")).header(CsrfCookie.HEADER, "x"),
        json(path, IDLE).cookie(csrfCookie(CSRF), csrfCookie(other)).header(CsrfCookie.HEADER, CSRF),
        json(path + "?_csrf=" + CSRF + "&" + CsrfCookie.HEADER + "=" + CSRF, IDLE).cookie(csrfCookie(CSRF)),
        json(path, IDLE));
    for (int i = 0; i < refused.size(); i++) {
      // Without a foreign Origin, which CORS alone would refuse.
      var response = send(refused.get(i).cookie(refreshCookie(token)));
      assertThat(response.getStatus()).as("request %d", i).isEqualTo(403);
      assertThat(response.getHeaders("Set-Cookie")).as("request %d", i).isEmpty();
    }
    verifyNothingWasAsked();
  }

  /**
   * As if the browser sent the cookies in spite of SameSite: from another site, and from a subdomain.
   * Says nothing about the CSRF protection: CORS alone refuses these origins. That one is proved by
   * {@link #withoutTheMatchingCsrfHeaderNothingHappens}.
   */
  @ParameterizedTest
  @ValueSource(strings = {"https://evil.example", "https://blog.massivemarketmanager.de"})
  void aRequestFromAnotherSiteIsRefused(String origin) throws Exception {
    for (var request : List.of(json(REFRESH, IDLE), post(REFRESH), post(LOGOUT))) {
      var response = send(request.cookie(refreshCookie(token), csrfCookie(CSRF)).header("Origin", origin));
      assertThat(response.getStatus()).isEqualTo(403);
      assertThat(response.getHeader("Access-Control-Allow-Origin")).isNull();
    }
    verifyNothingWasAsked();
  }

  /** Whatever Spring MVC takes for one of the two endpoints, the CSRF protection has to recognise too. */
  @ParameterizedTest
  @ValueSource(strings = {"/api/auth/%73ession/refresh", "/api/auth/session/%6Cogout", "/%61pi/auth/session/refresh",
      "/api/auth/session/refresh/", "/api/auth//session/refresh", "/api/auth/session;x/refresh", "/api/auth/session/logout;x",
      "/api/auth/session%2Frefresh", "/api/auth/session/./refresh", "/API/auth/session/refresh"})
  void noSpellingOfThePathGetsAroundTheCsrfProtection(String path) throws Exception {
    var response = mvc.perform(json(path, IDLE).cookie(refreshCookie(token), csrfCookie(CSRF))).andReturn().getResponse();

    // 400: the firewall of Spring Security, 404 and 405: no endpoint of ours
    assertThat(response.getStatus()).isIn(400, 403, 404, 405);
    assertThat(response.getHeaders("Set-Cookie")).isEmpty();
    verifyNothingWasAsked();
  }

  // ----- signing in from another site -----

  /** What a page can send to another site without asking first: forms and plain text. */
  @ParameterizedTest
  @ValueSource(strings = {"text/plain", "application/x-www-form-urlencoded", "multipart/form-data; boundary=b"})
  void signingInNeedsJson(String type) throws Exception {
    var response = send(post(SIGN_IN).header("Content-Type", type).content(CREDENTIALS));

    assertThat(response.getStatus()).isEqualTo(415);
    verify(users, never()).findByEmail(any());
  }

  /** SameSite would not help against a subdomain: for a browser it belongs to the same site. */
  @ParameterizedTest
  @ValueSource(strings = {"https://evil.example", "https://blog.massivemarketmanager.de", "http://massivemarketmanager.de",
      "https://massivemarketmanager.de.evil.example", "null"})
  void noOtherOriginCanSignIn(String origin) throws Exception {
    var question = mvc.perform(options(SIGN_IN).header("Origin", origin).header("Access-Control-Request-Method", "POST")
        .header("Access-Control-Request-Headers", "content-type")).andReturn().getResponse();
    var request = send(json(SIGN_IN, CREDENTIALS).header("Origin", origin));

    for (var response : List.of(question, request)) {
      assertThat(response.getStatus()).isEqualTo(403);
      assertThat(response.getHeader("Access-Control-Allow-Origin")).isNull();
    }
    verify(users, never()).findByEmail(any());
  }

  @Test
  void ourOwnPageCanSignIn() throws Exception {
    var response = send(json(SIGN_IN, CREDENTIALS).header("Origin", "https://massivemarketmanager.de"));

    assertThat(response.getStatus()).isEqualTo(200);
  }

  /** Refused before Spring Security, which adds the header to all other answers. */
  @Test
  void anOversizedRequestIsNotCachedEither() throws Exception {
    assertThat(send(withCsrf(json(REFRESH, " ".repeat(10_000)))).getStatus()).isEqualTo(413);
  }
}
