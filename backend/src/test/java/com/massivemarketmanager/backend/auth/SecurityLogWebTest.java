package com.massivemarketmanager.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.massivemarketmanager.backend.config.SecurityConfig;
import com.massivemarketmanager.backend.limits.KnownDevices;
import com.massivemarketmanager.backend.limits.Limit;
import com.massivemarketmanager.backend.limits.Limiter;
import com.massivemarketmanager.backend.limits.MutableClock;
import com.massivemarketmanager.backend.limits.SignInGuard;
import com.massivemarketmanager.backend.limits.TooManyAttemptsException;
import com.massivemarketmanager.backend.security.SecurityLog;
import com.massivemarketmanager.backend.security.SecurityLogLines;
import com.massivemarketmanager.backend.user.AccountStatus;
import com.massivemarketmanager.backend.user.CurrentUser;
import com.massivemarketmanager.backend.user.CurrentUserService;
import com.massivemarketmanager.backend.user.User;
import com.massivemarketmanager.backend.user.UserMapperImpl;
import com.massivemarketmanager.backend.user.UserRepository;
import com.massivemarketmanager.backend.user.UserRole;
import jakarta.servlet.http.Cookie;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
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
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionOperations;

/**
 * Which request writes which security event (#171), through all filters, the controller and the services;
 * only the database is replaced. The same with PostgreSQL, from the sign-up to the sign-out:
 * SecurityLogPostgresTest.
 */
@WebMvcTest(controllers = AuthController.class)
@Import({SecurityConfig.class, KnownDevices.class, AccessTokens.class, RefreshTokenSigner.class, Limiter.class,
    SignInGuard.class, AuthService.class, TokenServiceImpl.class, VerificationService.class, PasswordBlocklist.class,
    UserMapperImpl.class})
@TestPropertySource(locations = "file:src/main/resources/application.properties",
    properties = {"security.jwt.secret=dGhlIHNlY3JldCBvZiB0aGUgdGVzdHMsIDMyIGJ5dGVzIQ==", "app.auth.public-sign-up=open",
        "app.auth.sign-up-min-duration=50ms",
        "app.limits.all-requests.burst=30", "app.limits.all-requests.refill=1", "app.limits.all-requests.per=1h",
        "app.limits.failed-sign-in.burst=8", "app.limits.failed-sign-in.refill=1", "app.limits.failed-sign-in.per=1h",
        "app.limits.all-sign-ups.burst=1000", "app.limits.all-sign-ups.refill=1000", "app.limits.all-sign-ups.per=1m",
        "app.limits.sign-up.burst=1000", "app.limits.sign-up.refill=1000", "app.limits.sign-up.per=1m"})
@ImportAutoConfiguration({SecurityAutoConfiguration.class, ServletWebSecurityAutoConfiguration.class,
    SecurityFilterAutoConfiguration.class})
@ExtendWith(OutputCaptureExtension.class)
class SecurityLogWebTest {

  private static final String REFRESH = "/api/auth/session/refresh";
  private static final String LOGOUT = "/api/auth/session/logout";
  private static final String ALICE = "alice@example.com";
  private static final String BOB = "bob@example.com";
  private static final String NOBODY = "nobody@example.com";
  private static final String PASSWORD = "four pears in the snow";
  private static final String WRONG = "five plums in the rain";
  private static final String LINK = SecureTokens.generate();
  private static final String CSRF = SecureTokens.generate();

  /** Everyone from somewhere else, because the counters of the limits are shared by all tests. */
  private static final AtomicInteger CLIENTS = new AtomicInteger();

  @TestConfiguration
  static class Parts {
    @Bean
    MutableClock clock() {
      return new MutableClock();
    }

    @Bean
    TransactionOperations transactions() {
      return TransactionOperations.withoutTransaction();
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
  @Autowired SecurityLog securityLog;
  @Autowired KnownDevices devices;
  @MockitoSpyBean PasswordEncoder encoder;
  @MockitoSpyBean Limiter limiter;

  @MockitoBean UserRepository users;
  @MockitoBean SessionRepository sessions;
  @MockitoBean RefreshTokenRepository refreshTokens;
  @MockitoBean EmailVerificationTokenRepository links;
  @MockitoBean PwnedPasswords pwned;
  @MockitoBean CurrentUserService currentUserService;
  @MockitoBean AuthMailOutbox mails;

  @RegisterExtension final SecurityLogLines lines = new SecurityLogLines();

  private final String client = "203.0.113." + CLIENTS.incrementAndGet();
  private final List<String> secrets = new ArrayList<>(
      List.of(ALICE, BOB, NOBODY, "example.com", PASSWORD, WRONG, LINK, SecureTokens.sha256Hex(LINK), CSRF));

  private User alice;
  private User bob;
  private EmailVerificationToken bobsLink;
  private String token;

  /** Alice (7) is signed in with session 70, a new sign-in gets session 71. Bob (9) has a sign-up link. */
  @BeforeEach
  void people() {
    securityLog.writeCounts(); // what an earlier test has left
    lines.clear();

    alice = User.builder().id(7L).email(ALICE).passwordHash(encoder.encode(PASSWORD))
        .accountStatus(AccountStatus.ACTIVE).build();
    when(users.findByEmail(ALICE)).thenReturn(Optional.of(alice));
    when(users.findByEmailForUpdate(ALICE)).thenReturn(Optional.of(alice));
    when(users.tryLockSignUp(anyString())).thenReturn(true);
    when(users.lockForSignIn(eq(7L), anyString())).thenReturn(Optional.of(7L));
    when(users.saveAndFlush(any())).thenAnswer(inv -> {
      User saved = inv.getArgument(0);
      saved.setId(8L);
      return saved;
    });

    var session = new Session(alice, clock.instant(), clock.instant().plus(Duration.ofHours(4)));
    ReflectionTestUtils.setField(session, "id", 70L);
    token = signer.issue(70, 7, session.getExpiresAt());
    String hash = SecureTokens.sha256Hex(token);
    secrets.addAll(List.of(token, hash));
    when(sessions.save(any())).thenAnswer(inv -> {
      Session saved = inv.getArgument(0);
      ReflectionTestUtils.setField(saved, "id", 71L);
      return saved;
    });
    when(refreshTokens.exchange(eq(hash), any(), any())).thenReturn(1);
    when(sessions.recordActivity(eq(hash), any(), any(), any())).thenReturn(1);
    when(refreshTokens.findSession(hash)).thenReturn(Optional.of(session));
    when(refreshTokens.findUserOfOpenSession(eq(hash), any())).thenReturn(Optional.of(7L));
    when(sessions.endAll(eq(7L), any())).thenReturn(1);

    bob = User.builder().id(9L).email(BOB).accountStatus(AccountStatus.PENDING).build();
    bobsLink = new EmailVerificationToken();
    bobsLink.setId(90L);
    bobsLink.setPurpose(TokenPurpose.SIGN_UP);
    bobsLink.setUser(bob);
    bobsLink.setCreatedAt(clock.instant());
    bobsLink.setExpiresAt(clock.instant().plusSeconds(600));
    when(links.findByTokenHashWithUser(SecureTokens.sha256Hex(LINK))).thenReturn(Optional.of(bobsLink));
    when(links.findById(90L)).thenReturn(Optional.of(bobsLink));
    when(links.reservePasswordLookup(eq(90L), org.mockito.ArgumentMatchers.anyInt())).thenReturn(1);
    when(users.findByIdForUpdate(9L)).thenReturn(Optional.of(bob));
  }

  /** After every test, and in everything that was logged, not only in our lines. */
  @AfterEach
  void nothingSecretWasLogged(CapturedOutput output) {
    assertThat(output.getAll()).doesNotContain(secrets.toArray(String[]::new));
  }

  // ----- helpers -----

  private static MockHttpServletRequestBuilder json(String path, String body) {
    return post(path).contentType(MediaType.APPLICATION_JSON).content(body);
  }

  private static MockHttpServletRequestBuilder signIn(String email, String password) {
    return json("/api/auth/sign-in", "{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}");
  }

  private static MockHttpServletRequestBuilder signUp(String email) {
    return json("/api/auth/sign-up", "{\"email\":\"" + email + "\"}");
  }

  private static MockHttpServletRequestBuilder confirm(String link, String email, String password) {
    return json("/api/auth/verify",
        "{\"token\":\"" + link + "\",\"email\":\"" + email + "\",\"password\":\"" + password + "\"}");
  }

  /** To one of the session endpoints, as our page sends it. */
  private static MockHttpServletRequestBuilder session(String path, String... refreshTokens) {
    var request = json(path, "{\"inactiveSeconds\":0}").cookie(new Cookie(SessionCookies.CSRF, CSRF))
        .header(CsrfCookie.HEADER, CSRF);
    for (String refreshToken : refreshTokens) {
      request.cookie(new Cookie(SessionCookies.REFRESH, refreshToken));
    }
    return request;
  }

  private static MockHttpServletRequestBuilder withAccessToken(String token) {
    return get("/api/users/me").header("Authorization", "Bearer " + token);
  }

  /** Performs the request, also the second pass of an asynchronous answer. */
  private MockHttpServletResponse send(MockHttpServletRequestBuilder request) throws Exception {
    MvcResult result = mvc.perform(request.header("User-Agent", "agent\nat=forged").with(r -> {
      r.setRemoteAddr(client);
      r.addHeader("X-Forwarded-For", "198.51.100.99"); // only Tomcat may use it, see TrustedProxyTest
      return r;
    })).andReturn();
    if (result.getRequest().isAsyncStarted()) {
      result.getAsyncResult(5_000);
      result = mvc.perform(asyncDispatch(result)).andReturn();
    }
    var response = result.getResponse();
    for (Cookie cookie : response.getCookies()) {
      if (!cookie.getValue().isEmpty()) {
        secrets.addAll(List.of(cookie.getValue(), SecureTokens.sha256Hex(cookie.getValue())));
      }
    }
    if (response.getContentAsString().contains("\"accessToken\":\"")) {
      secrets.add(response.getContentAsString().replaceFirst(".*\"accessToken\":\"([^\"]+)\".*", "$1"));
    }
    return response;
  }

  private int status(MockHttpServletRequestBuilder request) throws Exception {
    return send(request).getStatus();
  }

  private String line(String event, String reason, Object user, Object session, int count) {
    return "at=" + clock.instant() + " event=" + event + " outcome=" + (reason.equals("-") ? "SUCCESS" : "FAILURE")
        + " reason=" + reason + " user=" + user + " session=" + session + " client=" + client + " count=" + count;
  }

  private String line(String event, String reason, Object user, Object session) {
    return line(event, reason, user, session, 1);
  }

  /** Exactly these lines since the last call, counted events included. */
  private void assertLogged(String... expected) {
    securityLog.writeCounts();
    assertThat(lines.all()).containsExactly(expected);
    lines.clear();
  }

  // ----- signing in -----

  @Test
  void signingIn() throws Exception {
    assertThat(status(signIn(ALICE, PASSWORD))).isEqualTo(200);
    assertLogged(line("SIGN_IN", "-", 7, 71));
  }

  /** One line each, and no query more: neither the time nor the size of the log tells them apart from outside. */
  @Test
  void aWrongPasswordAndAnUnknownAddressDifferOnlyInTheUser() throws Exception {
    clearInvocations(users);
    assertThat(status(signIn(NOBODY, WRONG))).isEqualTo(401);
    verify(users).findByEmail(NOBODY);
    verifyNoMoreInteractions(users);
    assertLogged(line("SIGN_IN", "INVALID_CREDENTIALS", "-", "-"));

    for (AccountStatus status : AccountStatus.values()) {
      alice.setAccountStatus(status);
      clearInvocations(users);
      assertThat(status(signIn(ALICE, WRONG))).isEqualTo(401);
      verify(users).findByEmail(ALICE);
      verifyNoMoreInteractions(users);
      assertLogged(line("SIGN_IN", "INVALID_CREDENTIALS", 7, "-"));
    }
  }

  @Test
  void aBlockedOrDeletedAccountWithTheRightPassword() throws Exception {
    alice.setAccountStatus(AccountStatus.BLOCKED);
    assertThat(status(signIn(ALICE, PASSWORD))).isEqualTo(400);
    assertLogged(line("SIGN_IN", "ACCOUNT_BLOCKED", 7, "-"));

    alice.setAccountStatus(AccountStatus.DELETED);
    assertThat(status(signIn(ALICE, PASSWORD))).isEqualTo(400);
    assertLogged(line("SIGN_IN", "ACCOUNT_DELETED", 7, "-"));
  }

  @Test
  void aBusyServer() throws Exception {
    doThrow(new PasswordHashingBusyException()).when(encoder).matches(any(), any());
    assertThat(status(signIn(ALICE, PASSWORD))).isEqualTo(503);
    assertLogged(line("SIGN_IN", "BUSY", "-", "-"));

    doThrow(new PasswordHashingBusyException()).when(encoder).encode(any());
    assertThat(status(confirm(LINK, BOB, PASSWORD))).isEqualTo(503);
    assertLogged(line("EMAIL_VERIFICATION", "BUSY", "-", "-"));
  }

  @Test
  void signInsOfABusyServerAreOneLine() throws Exception {
    doThrow(new PasswordHashingBusyException()).when(encoder).matches(any(), any());

    for (String email : List.of(ALICE, NOBODY, ALICE)) {
      assertThat(status(signIn(email, PASSWORD))).isEqualTo(503);
    }

    assertThat(lines.all()).isEmpty(); // not one line each
    assertLogged(line("SIGN_IN", "BUSY", "-", "-", 3));
  }

  /** Only the log knows that the password was right; the client sees a busy server. */
  @Test
  void anAccountThatChangedDuringTheSignInHasItsOwnReasonButTheAnswerOfABusyServer() throws Exception {
    when(users.lockForSignIn(eq(7L), anyString())).thenReturn(Optional.empty());
    var changed = send(signIn(ALICE, PASSWORD));
    assertThat(lines.all()).containsExactly(line("SIGN_IN", "ACCOUNT_CHANGED", 7, "-")); // at once, not counted
    assertLogged(line("SIGN_IN", "ACCOUNT_CHANGED", 7, "-"));

    doThrow(new PasswordHashingBusyException()).when(encoder).matches(any(), any());
    var busy = send(signIn(ALICE, PASSWORD));

    assertThat(changed.getStatus()).isEqualTo(503);
    assertThat(changed.getContentAsString()).isEqualTo("{\"error\":\"SERVER_BUSY\"}");
    assertThat(changed.getHeader("Retry-After")).isEqualTo("2");
    assertThat(answer(changed)).isEqualTo(answer(busy));
  }

  // ----- signing in after wrong passwords -----

  private void wrongPasswords(int count, String email) throws Exception {
    for (int i = 0; i < count; i++) {
      assertThat(status(signIn(email, WRONG))).isEqualTo(401);
    }
  }

  @Test
  void wrongPasswordsAreOneLineForEachAccountAndOneForAllUnknownAddresses() throws Exception {
    wrongPasswords(3, ALICE);
    wrongPasswords(1, NOBODY);
    wrongPasswords(1, "somebody.else@example.com");

    assertThat(lines.all()).isEmpty(); // not one line each
    assertLogged(line("SIGN_IN", "INVALID_CREDENTIALS", 7, "-", 3), line("SIGN_IN", "INVALID_CREDENTIALS", "-", "-", 2));
  }

  /** The account stays visible, however many clients try it. */
  @Test
  void wrongPasswordsForOneAccountFromManyClientsAreBounded() throws Exception {
    for (int i = 1; i <= 12; i++) {
      String from = "198.51.100." + i;
      assertThat(mvc.perform(signIn(ALICE, WRONG).with(r -> {
        r.setRemoteAddr(from);
        return r;
      })).andReturn().getResponse().getStatus()).isEqualTo(401);
    }

    assertThat(lines.all()).isEmpty();
    securityLog.writeCounts();
    String known = "event=SIGN_IN outcome=FAILURE reason=INVALID_CREDENTIALS user=7 session=- client=";
    assertThat(lines.withoutTime()).containsExactly(known + "198.51.100.1 count=1", known + "198.51.100.2 count=1",
        known + "198.51.100.3 count=1", known + "198.51.100.4 count=1", known + "198.51.100.5 count=1",
        known + "- count=7");
  }

  /** The wrong passwords that were only needed to get to the pause or to the end of the budget. */
  private void forgetWhatWasLogged() {
    securityLog.writeCounts();
    lines.clear();
  }

  private List<String> logged() {
    securityLog.writeCounts();
    return lines.all();
  }

  /** Even the right password is refused then; an address without an account is paused alike. */
  @Test
  void aPauseIsOneLineForAllRefusals() throws Exception {
    wrongPasswords(5, ALICE);
    forgetWhatWasLogged();

    for (int i = 0; i < 4; i++) {
      assertThat(status(signIn(ALICE, PASSWORD))).isEqualTo(429);
    }
    assertThat(lines.all()).isEmpty(); // not one line each
    assertLogged(line("SIGN_IN", "SIGN_IN_PAUSED", "-", "-", 4));
  }

  /** One password tried on many addresses: the client is stopped, although no address is paused. */
  @Test
  void aUsedUpBudgetOfWrongPasswordsHasItsOwnReason() throws Exception {
    for (int i = 0; i < 8; i++) {
      wrongPasswords(1, "user" + i + "@example.com");
    }
    forgetWhatWasLogged();

    for (int i = 10; i < 13; i++) {
      assertThat(status(signIn("user" + i + "@example.com", WRONG))).isEqualTo(429);
    }
    assertLogged(line("SIGN_IN", "WRONG_PASSWORD_LIMIT", "-", "-", 3));
  }

  @Test
  void bothReasonsOfOneClientAreCountedApart() throws Exception {
    wrongPasswords(5, ALICE);
    assertThat(status(signIn(ALICE, WRONG))).isEqualTo(429);
    wrongPasswords(3, NOBODY);

    assertThat(status(signIn(BOB, WRONG))).isEqualTo(429); // the budget of the client
    assertThat(status(signIn(ALICE, WRONG))).isEqualTo(429); // the pause of the address, which is checked first
    assertThat(status(signIn(BOB, WRONG))).isEqualTo(429);
    assertThat(status(signIn(ALICE, WRONG))).isEqualTo(429);

    assertThat(logged()).containsExactlyInAnyOrder(line("SIGN_IN", "SIGN_IN_PAUSED", "-", "-", 3),
        line("SIGN_IN", "WRONG_PASSWORD_LIMIT", "-", "-", 2), line("SIGN_IN", "INVALID_CREDENTIALS", 7, "-", 5),
        line("SIGN_IN", "INVALID_CREDENTIALS", "-", "-", 3));
  }

  /** A device cookie of somebody else: then the guard counts the ordinary limits, see SignInGuard. */
  private MockHttpServletRequestBuilder signInWithAStrangersDevice() {
    String device = devices.cookie(User.builder().id(66L).email("stranger@example.com").passwordHash("h").build())
        .getValue();
    secrets.add(device);
    return signIn(ALICE, PASSWORD).cookie(new Cookie(KnownDevices.COOKIE, device));
  }

  @Test
  void anOrdinaryLimitIsNoEvent() throws Exception {
    for (Limit limit : List.of(Limit.SIGN_IN, Limit.ALL_REQUESTS)) {
      doThrow(new TooManyAttemptsException(Duration.ofSeconds(5))).when(limiter).take(any(), eq(limit));
      clearInvocations(limiter);
      assertThat(status(signInWithAStrangersDevice())).isEqualTo(429);
      verify(limiter).take(client, limit); // by the guard: the interceptor leaves this request to it
      doCallRealMethod().when(limiter).take(any(), any());
    }

    doThrow(new TooManyAttemptsException(Duration.ofSeconds(5))).when(limiter).take(any(), eq(Limit.SIGN_IN));
    assertThat(status(signIn(ALICE, PASSWORD))).isEqualTo(429); // by the interceptor
    assertLogged();
  }

  /** The time to wait was always different; nothing else may be, or the reason could be seen from outside. */
  @Test
  void theAnswerDoesNotTellTheReason() throws Exception {
    wrongPasswords(5, ALICE);
    wrongPasswords(3, NOBODY);
    var paused = send(signIn(ALICE, WRONG));
    var budget = send(signIn(BOB, WRONG));
    doThrow(new TooManyAttemptsException(Duration.ofSeconds(5))).when(limiter).take(any(), eq(Limit.SIGN_IN));
    var ordinary = send(signIn(ALICE, WRONG));

    assertThat(paused.getStatus()).isEqualTo(429);
    assertThat(paused.getContentAsString()).isEqualTo("{\"error\":\"TOO_MANY_ATTEMPTS\"}");
    assertThat(paused.getHeader("Cache-Control")).isEqualTo("no-store");
    assertThat(Long.parseLong(paused.getHeader("Retry-After"))).isBetween(50L, 60L); // the first pause: a minute
    assertThat(Long.parseLong(budget.getHeader("Retry-After"))).isBetween(3_500L, 3_600L); // one an hour in this test
    String shape = answer(ordinary).replaceFirst("Retry-After=\\[5]", "Retry-After=[n]");
    assertThat(shape).contains("Retry-After=[n]");
    for (var response : List.of(paused, budget)) {
      assertThat(answer(response).replaceFirst("Retry-After=\\[\\d+]", "Retry-After=[n]")).isEqualTo(shape);
    }
  }

  @Test
  void aBrokenLogDoesNotLetARefusedSignInThrough() throws Exception {
    wrongPasswords(5, ALICE);
    lines.failFor(_ -> true);

    assertThat(status(signIn(ALICE, PASSWORD))).isEqualTo(429);
    securityLog.writeCounts();
    assertThat(status(signIn(ALICE, PASSWORD))).isEqualTo(429);
  }

  // ----- signing up and confirming -----

  @ParameterizedTest
  @EnumSource(AccountStatus.class)
  void signingUpWithAnAddressThatHasAnAccount(AccountStatus status) throws Exception {
    alice.setAccountStatus(status);

    assertThat(status(signUp(ALICE))).isEqualTo(202);
    assertLogged(line("REGISTRATION", "-", 7, "-"));
  }

  @Test
  void signingUpWithANewAddressOrWhileAnotherSignUpRuns() throws Exception {
    assertThat(status(signUp(NOBODY))).isEqualTo(202);
    assertLogged(line("REGISTRATION", "-", 8, "-"));

    when(users.tryLockSignUp(anyString())).thenReturn(false);
    assertThat(status(signUp(NOBODY))).isEqualTo(202);
    assertLogged(line("REGISTRATION", "-", "-", "-"));
  }

  /** The account of the lost race was rolled back, so its id must not appear. */
  @Test
  void signingUpThatFailsIsAnsweredTheSameAndLoggedOnce() throws Exception {
    doThrow(new DataIntegrityViolationException("dup", new SQLException("duplicate key", "23505")))
        .when(users).saveAndFlush(any());
    assertThat(status(signUp(NOBODY))).isEqualTo(202);
    assertLogged(line("REGISTRATION", "-", "-", "-"));

    doThrow(new IllegalStateException("no database")).when(users).saveAndFlush(any());
    assertThat(status(signUp(NOBODY))).isEqualTo(202);
    assertLogged(line("REGISTRATION", "ERROR", "-", "-"));
  }

  @Test
  void signingUpWhileTheQuotaIsUsedUp() throws Exception {
    doReturn(Duration.ofHours(1)).when(limiter).tryTakeSignUp();

    assertThat(status(signUp(NOBODY))).isEqualTo(503);
    assertThat(status(signUp(ALICE))).isEqualTo(503);
    assertThat(lines.all()).isEmpty();
    assertLogged(line("REGISTRATION", "SIGN_UP_CLOSED", "-", "-", 2));
  }

  @Test
  void confirming() throws Exception {
    assertThat(status(confirm(LINK, BOB, PASSWORD))).isEqualTo(204);
    assertLogged(line("EMAIL_VERIFICATION", "-", 9, "-"));

    bobsLink.setUsed(true);
    assertThat(status(confirm(LINK, BOB, PASSWORD))).isEqualTo(400);
    assertLogged(line("EMAIL_VERIFICATION", "ALREADY_CONFIRMED", 9, "-"));
  }

  @Test
  void confirmingThatFails() throws Exception {
    assertThat(status(confirm("unknown", BOB, PASSWORD))).isEqualTo(400);
    assertLogged(line("EMAIL_VERIFICATION", "INVALID_LINK", "-", "-"));

    assertThat(status(confirm(LINK, ALICE, PASSWORD))).isEqualTo(400);
    assertLogged(line("EMAIL_VERIFICATION", "INVALID_LINK_OR_EMAIL", 9, "-"));

    when(pwned.contains(WRONG)).thenReturn(true);
    assertThat(status(confirm(LINK, BOB, WRONG))).isEqualTo(400);
    assertLogged(line("EMAIL_VERIFICATION", "PASSWORD_COMPROMISED", 9, "-"));

    bobsLink.setExpiresAt(clock.instant().minusSeconds(1));
    assertThat(status(confirm(LINK, BOB, PASSWORD))).isEqualTo(400);
    assertLogged(line("EMAIL_VERIFICATION", "LINK_EXPIRED", 9, "-"));
  }

  // ----- sessions -----

  @Test
  void refreshing() throws Exception {
    assertThat(status(session(REFRESH, token))).isEqualTo(200);
    assertLogged(line("TOKEN_REFRESH", "-", 7, 70));

    assertThat(status(session(REFRESH))).isEqualTo(401);
    assertLogged(line("TOKEN_REFRESH", "INVALID_REFRESH_TOKEN", "-", "-"));

    String unknown = signer.issue(80, 7, clock.instant().plusSeconds(600));
    secrets.add(unknown);
    assertThat(status(session(REFRESH, unknown))).isEqualTo(401);
    assertLogged(line("TOKEN_REFRESH", "INVALID_REFRESH_TOKEN", 7, 80));
  }

  private void exchangedBefore(Duration ago) {
    when(refreshTokens.exchange(any(), any(), any())).thenReturn(0);
    when(refreshTokens.findExchangedAt(any(), any(), any())).thenReturn(Optional.of(clock.instant().minus(ago)));
  }

  @Test
  void refreshingTwiceAtTheSameTime() throws Exception {
    exchangedBefore(Duration.ofSeconds(2));

    assertThat(status(session(REFRESH, token))).isEqualTo(409);
    assertLogged(line("TOKEN_REFRESH", "REFRESH_TOKEN_ALREADY_EXCHANGED", 7, 70));
  }

  @Test
  void aRefreshTokenThatIsUsedAgain() throws Exception {
    exchangedBefore(Duration.ofMinutes(1));

    assertThat(status(session(REFRESH, token))).isEqualTo(401);
    assertThat(lines.all()).containsExactly(line("TOKEN_REUSED", "ALL_SESSIONS_ENDED", 7, 70)); // at once
    assertLogged(line("TOKEN_REUSED", "ALL_SESSIONS_ENDED", 7, 70),
        line("TOKEN_REFRESH", "INVALID_REFRESH_TOKEN", 7, 70));
  }

  @Test
  void signingOutIsAnEventOnlyIfItEndsSomething() throws Exception {
    assertThat(status(session(LOGOUT, token))).isEqualTo(204);
    assertLogged(line("SIGN_OUT", "-", 7, 70));

    assertThat(status(session(LOGOUT))).isEqualTo(204);
    when(refreshTokens.findUserOfOpenSession(any(), any())).thenReturn(Optional.empty());
    assertThat(status(session(LOGOUT, token))).isEqualTo(204);
    assertLogged();
  }

  @Test
  void signingOutWithTheCookiesOfTwoUsers() throws Exception {
    String bobs = signer.issue(90, 9, clock.instant().plusSeconds(600));
    secrets.add(bobs);
    when(refreshTokens.findUserOfOpenSession(eq(SecureTokens.sha256Hex(bobs)), any())).thenReturn(Optional.of(9L));
    when(sessions.endAll(eq(9L), any())).thenReturn(1);

    assertThat(status(session(LOGOUT, token, bobs))).isEqualTo(204);
    assertLogged(line("SIGN_OUT", "-", 7, 70), line("SIGN_OUT", "-", 9, 90));
  }

  // ----- counted events -----

  @Test
  void unknownLinksAreCountedAndKnownOnesAreNot() throws Exception {
    for (int i = 0; i < 3; i++) {
      assertThat(status(confirm("unknown" + i, BOB, PASSWORD))).isEqualTo(400);
    }
    assertThat(lines.all()).isEmpty();
    assertLogged(line("EMAIL_VERIFICATION", "INVALID_LINK", "-", "-", 3));

    bobsLink.setFailedChecks(VerificationService.MAX_FAILED_CHECKS); // the same reason, but the account is known
    assertThat(status(confirm(LINK, BOB, PASSWORD))).isEqualTo(400);
    assertThat(status(confirm(LINK, BOB, PASSWORD))).isEqualTo(400);
    assertLogged(line("EMAIL_VERIFICATION", "INVALID_LINK", 9, "-"), line("EMAIL_VERIFICATION", "INVALID_LINK", 9, "-"));
  }

  @Test
  void failedRefreshesAreCountedAndThoseWithAGenuineCookiePerSession() throws Exception {
    assertThat(status(session(REFRESH))).isEqualTo(401);
    assertThat(status(session(REFRESH, "forged"))).isEqualTo(401);
    assertThat(status(session(REFRESH, token, token))).isEqualTo(401);
    assertThat(lines.all()).isEmpty();
    assertLogged(line("TOKEN_REFRESH", "INVALID_REFRESH_TOKEN", "-", "-", 3));

    String unknown = signer.issue(80, 7, clock.instant().plusSeconds(600));
    secrets.add(unknown);
    assertThat(status(session(REFRESH, unknown))).isEqualTo(401);
    assertThat(status(session(REFRESH, unknown))).isEqualTo(401);
    exchangedBefore(Duration.ofSeconds(2));
    assertThat(status(session(REFRESH, token))).isEqualTo(409);
    assertThat(lines.all()).isEmpty();
    assertLogged(line("TOKEN_REFRESH", "INVALID_REFRESH_TOKEN", 7, 80, 2),
        line("TOKEN_REFRESH", "REFRESH_TOKEN_ALREADY_EXCHANGED", 7, 70, 1));
  }

  @Test
  void rejectedAccessTokens() throws Exception {
    String expired = accessTokens.create(7, 70, clock.instant().minusSeconds(1)).token();
    String live = accessTokens.create(7, 70, clock.instant().plusSeconds(600)).token();
    secrets.addAll(List.of(expired, live));

    assertThat(status(withAccessToken(expired))).isEqualTo(401);
    assertThat(status(withAccessToken(expired))).isEqualTo(401);
    assertThat(status(withAccessToken("nonsense"))).isEqualTo(401);
    assertThat(status(withAccessToken(live))).isEqualTo(401); // the session is over
    assertLogged(line("ACCESS_TOKEN_REJECTED", "EXPIRED", "-", "-", 2),
        line("ACCESS_TOKEN_REJECTED", "INVALID", "-", "-", 1),
        line("ACCESS_TOKEN_REJECTED", "SESSION_OVER", 7, 70, 1));

    when(sessions.findSignedIn(eq(7L), eq(70L), any(), any()))
        .thenReturn(Optional.of(new CurrentUser(7L, UserRole.USER, 70L)));
    assertThat(status(withAccessToken(live))).isEqualTo(404); // let in; there is no such page in this test
    assertThat(status(get("/api/users/me"))).isEqualTo(401);
    assertLogged();
  }

  /** The answer to a sign-up passes the filters a second time. */
  @Test
  void aRejectedAccessTokenOfAnAsynchronousAnswerCountsOnce() throws Exception {
    assertThat(status(signUp(ALICE).header("Authorization", "Bearer nonsense"))).isEqualTo(202);

    assertLogged(line("REGISTRATION", "-", 7, "-"), line("ACCESS_TOKEN_REJECTED", "INVALID", "-", "-", 1));
  }

  @Test
  void requestsBeyondTheOverallLimitAreNoEvent() throws Exception {
    int refused = 0;
    for (int i = 0; i < 40; i++) {
      if (status(withAccessToken("nonsense")) == 429) {
        refused++;
      }
    }

    assertThat(refused).isEqualTo(10);
    assertLogged(line("ACCESS_TOKEN_REJECTED", "INVALID", "-", "-", 30));
  }

  @Test
  void refusalsBecauseOfTheCsrfToken() throws Exception {
    var refreshCookie = new Cookie(SessionCookies.REFRESH, token);
    var csrfCookie = new Cookie(SessionCookies.CSRF, CSRF);
    assertThat(status(json(REFRESH, "{\"inactiveSeconds\":0}").cookie(refreshCookie))).isEqualTo(403);
    assertThat(status(post(LOGOUT).cookie(refreshCookie, csrfCookie))).isEqualTo(403);
    assertThat(status(post(LOGOUT).cookie(refreshCookie, csrfCookie).header(CsrfCookie.HEADER, "other")))
        .isEqualTo(403);

    assertLogged(line("CSRF_REFUSED", "MISSING", "-", "-", 1), line("CSRF_REFUSED", "INVALID", "-", "-", 2));
  }

  /** The same handler answers when somebody who is signed in may not open a page. */
  @Test
  void aRefusalForAnotherReasonIsNotCountedAsCsrf() throws Exception {
    when(sessions.findSignedIn(eq(7L), eq(70L), any(), any()))
        .thenReturn(Optional.of(new CurrentUser(7L, UserRole.USER, 70L)));
    String live = accessTokens.create(7, 70, clock.instant().plusSeconds(600)).token();
    secrets.add(live);

    assertThat(status(get("/webjars/any.js").header("Authorization", "Bearer " + live))).isEqualTo(403);
    assertLogged();
  }

  @Test
  void aRequestFromAForeignOriginIsNoEvent() throws Exception {
    assertThat(status(signIn(ALICE, PASSWORD).header("Origin", "https://evil.example"))).isEqualTo(403);
    assertLogged();
  }

  @Test
  void whatIsNoSecurityEvent() throws Exception {
    assertThat(status(signIn("no address", PASSWORD))).isEqualTo(400);
    assertThat(status(json("/api/auth/verify/check", "{\"token\":\"unknown\"}"))).isEqualTo(400);
    assertThat(status(get("/api/auth/me"))).isEqualTo(401);

    assertLogged();
  }

  // ----- a log that fails -----

  /** Everything a client could notice. */
  private static String answer(MockHttpServletResponse response) throws Exception {
    var headers = response.getHeaderNames().stream().sorted()
        .map(name -> name + "=" + (name.equals("Set-Cookie") ? response.getHeaders(name).size() : response.getHeaders(name)))
        .toList();
    return response.getStatus() + "|" + headers + "|"
        + response.getContentAsString().replaceFirst("\"accessToken\":\"[^\"]+\"", "");
  }

  private List<String> answers() throws Exception {
    var answers = new ArrayList<String>();
    for (var request : List.of(signIn(ALICE, PASSWORD), signIn(ALICE, WRONG), signIn(NOBODY, WRONG), signUp(ALICE),
        confirm("unknown", BOB, PASSWORD), session(REFRESH, token), session(REFRESH), session(LOGOUT, token),
        withAccessToken("nonsense"), post(LOGOUT))) {
      answers.add(answer(send(request)));
    }
    securityLog.writeCounts();
    return answers;
  }

  @Test
  void aBrokenLogChangesNoAnswer() throws Exception {
    var answers = answers();
    assertThat(lines.all()).hasSize(answers.size());

    lines.failFor(_ -> true);

    assertThat(answers()).isEqualTo(answers);
  }

  @Test
  void aBrokenLogDoesNotKeepSessionsAlive() throws Exception {
    exchangedBefore(Duration.ofMinutes(1));
    lines.failFor(_ -> true);

    assertThat(status(session(REFRESH, token))).isEqualTo(401);

    verify(sessions).endAll(eq(7L), any());
  }
}
