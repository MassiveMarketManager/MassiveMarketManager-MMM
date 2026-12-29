package com.massivemarketmanager.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.massivemarketmanager.backend.config.PasswordConfig;
import com.massivemarketmanager.backend.config.SecurityConfig;
import com.massivemarketmanager.backend.limits.KnownDevices;
import com.massivemarketmanager.backend.limits.Limiter;
import com.massivemarketmanager.backend.limits.SignInGuard;
import com.massivemarketmanager.backend.user.AccountStatus;
import com.massivemarketmanager.backend.user.CurrentUserService;
import com.massivemarketmanager.backend.user.User;
import com.massivemarketmanager.backend.user.UserMapperImpl;
import com.massivemarketmanager.backend.user.UserRepository;
import jakarta.servlet.http.Cookie;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.ParameterizedTest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration;
import org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterAutoConfiguration;
import org.springframework.boot.security.autoconfigure.web.servlet.ServletWebSecurityAutoConfiguration;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.support.TransactionOperations;

/**
 * Sign-up and sign-in through the real controller, service, password encoder and error handler:
 * the HTTP response must be identical whether an address is unknown or belongs to an account in
 * any status, also when the two are chained. The user table is an in-memory map, verification
 * tokens are mocked.
 */
@WebMvcTest(controllers = AuthController.class)
@Import({SecurityConfig.class, PasswordConfig.class, AuthService.class, UserMapperImpl.class,
    AuthEnumerationWebTest.NoTransactions.class, Limiter.class, SignInGuard.class, KnownDevices.class,
    AccessTokens.class, RefreshTokenSigner.class})
@TestPropertySource(properties = {"security.jwt.secret=dGhlIHNlY3JldCBvZiB0aGUgdGVzdHMsIDMyIGJ5dGVzIQ==",
    "app.auth.public-sign-up=open", // closed: SignUpByInvitationWebTest
    // the wrong passwords of one cookie are more than the usual ten at once
    "app.limits.device-sign-in.burst=100", "app.limits.device-sign-in.refill=1", "app.limits.device-sign-in.per=1h",
    "app.limits.account-sign-in.burst=100", "app.limits.account-sign-in.refill=1", "app.limits.account-sign-in.per=1h",
    "app.limits.all-sign-ups.burst=1000", "app.limits.all-sign-ups.refill=1000", "app.limits.all-sign-ups.per=1m"})
@ImportAutoConfiguration({SecurityAutoConfiguration.class, ServletWebSecurityAutoConfiguration.class,
    SecurityFilterAutoConfiguration.class})
class AuthEnumerationWebTest {

  @TestConfiguration
  static class NoTransactions {
    @Bean
    TransactionOperations transactionOperations() {
      return TransactionOperations.withoutTransaction();
    }

    @Bean
    java.time.Clock clock() {
      return java.time.Clock.systemUTC();
    }
  }

  private static final String KNOWN = "known@example.com";
  private static final String UNKNOWN = "unknown@example.com";
  private static final String PASSWORD = "the owner's own password";

  @Autowired MockMvc mvc;
  @Autowired PasswordEncoder encoder;
  @Autowired KnownDevices devices;

  @MockitoBean UserRepository users;
  @MockitoBean VerificationService verificationService;
  @MockitoBean TokenService tokenService;
  @MockitoBean CurrentUserService currentUserService;
  @MockitoBean AuthMailOutbox mails;

  private final Map<String, User> table = new HashMap<>();

  @BeforeEach
  void inMemoryUsers() {
    table.clear();
    when(users.findByEmail(anyString())).thenAnswer(inv -> Optional.ofNullable(table.get(inv.<String>getArgument(0))));
    when(users.findByEmailForUpdate(anyString())).thenAnswer(inv -> Optional.ofNullable(table.get(inv.<String>getArgument(0))));
    when(users.tryLockSignUp(anyString())).thenReturn(true);
    when(users.saveAndFlush(any())).thenAnswer(inv -> {
      User u = inv.getArgument(0);
      table.put(u.getEmail(), u);
      return u;
    });
    when(verificationService.issueLink(any())).thenReturn(true);
  }

  private void known(AccountStatus status) {
    var user = User.builder().id(1L).email(KNOWN).passwordHash(encoder.encode(PASSWORD)).build();
    user.setAccountStatus(status);
    table.put(KNOWN, user);
  }

  /** Performs the request; sign-up answers asynchronously, so its result is dispatched. */
  /** Shared by all tests, like the counters of the limits. */
  private static final java.util.concurrent.atomic.AtomicInteger CLIENTS = new java.util.concurrent.atomic.AtomicInteger();

  private static String newClient() {
    int n = CLIENTS.incrementAndGet();
    return "198.51." + n / 250 + "." + (n % 250 + 1);
  }

  private MockHttpServletResponse call(String path, String email, String password) throws Exception {
    String client = newClient(); // everyone from somewhere else: limits are tested below
    MvcResult result = mvc.perform(post(path).with(request -> {
      request.setRemoteAddr(client);
      return request;
    }).contentType(MediaType.APPLICATION_JSON)
            .content("{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}"))
        .andReturn();
    if (result.getRequest().isAsyncStarted()) {
      result.getAsyncResult(5_000);
      result = mvc.perform(asyncDispatch(result)).andReturn();
    }
    return result.getResponse();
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
    String unknown = fingerprint(call("/api/auth/sign-up", UNKNOWN, "a new password"));

    assertThat(unknown).isEqualTo("202||null|null");
    assertThat(responses).allSatisfy(r -> assertThat(r).endsWith(" -> " + unknown));
  }

  /** Pages handling secret tokens must not leak them to other sites through the Referer header. */
  @Test
  void responsesSendNoReferrer() throws Exception {
    assertThat(call("/api/auth/sign-up", UNKNOWN, "x").getHeader("Referrer-Policy")).isEqualTo("no-referrer");
  }

  /**
   * The attacker signs an address up (old clients still send a password, which is ignored) and
   * then tries to sign in with that password. That must not tell a new address from an existing
   * one in any status.
   */
  @Test
  void signUpThenSignInWithTheSamePasswordAnswersTheSameForEveryAddress() throws Exception {
    String attackerPassword = "the attacker's password";
    call("/api/auth/sign-up", UNKNOWN, attackerPassword);
    String unknown = fingerprint(call("/api/auth/sign-in", UNKNOWN, attackerPassword));
    assertThat(unknown).startsWith("401|{\"error\":\"INVALID_CREDENTIALS\"}");

    for (AccountStatus status : AccountStatus.values()) {
      known(status);
      call("/api/auth/sign-up", KNOWN, attackerPassword);
      assertThat(fingerprint(call("/api/auth/sign-in", KNOWN, attackerPassword)))
          .as(status.name()).isEqualTo(unknown);
    }
  }

  /** The response never comes earlier than the minimum duration, so timing cannot tell cases apart. */
  @Test
  void signUpNeverAnswersEarlierThanTheMinimumDuration() throws Exception {
    known(AccountStatus.BLOCKED); // the cheapest path: nothing is written
    long start = System.nanoTime();

    call("/api/auth/sign-up", KNOWN, "a new password");

    assertThat(Duration.ofNanos(System.nanoTime() - start)).isGreaterThanOrEqualTo(Duration.ofMillis(250));
  }

  @Test
  void aLostSignUpRaceAnswersTheSameToo() throws Exception {
    // doThrow: when(...) would call the in-memory answer with a null argument
    doThrow(new DataIntegrityViolationException("dup",
        new SQLException("duplicate key", "23505")))
        .when(users).saveAndFlush(any());

    assertThat(fingerprint(call("/api/auth/sign-up", UNKNOWN, "a new password"))).isEqualTo("202||null|null");
  }

  @Test
  void signInWithoutTheRightPasswordAnswersTheSameForEveryAddress() throws Exception {
    String unknown = fingerprint(call("/api/auth/sign-in", UNKNOWN, "some password"));
    assertThat(unknown).startsWith("401|{\"error\":\"INVALID_CREDENTIALS\"}");

    for (AccountStatus status : AccountStatus.values()) {
      known(status);
      assertThat(fingerprint(call("/api/auth/sign-in", KNOWN, "a wrong password")))
          .as(status.name()).isEqualTo(unknown);
    }
  }
  /** A failure inside sign-up is answered like a success (no 500 that only some addresses get). */
  @Test
  void aFailingSignUpAnswersTheSameToo() throws Exception {
    org.mockito.Mockito.doThrow(new org.springframework.dao.DataAccessResourceFailureException("db down"))
        .when(users).findByEmailForUpdate(anyString());

    assertThat(fingerprint(call("/api/auth/sign-up", UNKNOWN, "x"))).isEqualTo("202||null|null");
  }

  /**
   * Bodies are tiny; a large one is refused before JSON parsing, on every path: also one that is
   * percent-encoded (it once slipped past a prefix check) and one that does not exist.
   */
  @ParameterizedTest
  @ValueSource(strings = {"/api/auth/sign-up", "/%61pi/auth/sign-up", "/api/%61uth/verify/check", "/no/such/path"})
  void oversizedRequestsAreRefusedOnEveryPath(String path) throws Exception {
    String big = "{\"email\":\"" + "a".repeat(20_000) + "@example.com\"}";
    int status = mvc.perform(post(java.net.URI.create(path)).contentType(MediaType.APPLICATION_JSON).content(big))
        .andReturn().getResponse().getStatus();
    assertThat(status).isEqualTo(413);
  }
  /**
   * #44: asking for the mail again is signing up again (same 202, at most two live links). The old
   * endpoint did nothing and answered success; it is gone, and a request to it touches nothing.
   */
  @Test
  void theOldResendEndpointNoLongerExists() throws Exception {
    int status = mvc.perform(post("/api/auth/resend-verification").contentType(MediaType.APPLICATION_JSON)
            .content("{\"email\":\"" + KNOWN + "\"}"))
        .andReturn().getResponse().getStatus();

    assertThat(status).isEqualTo(404);
    org.mockito.Mockito.verifyNoInteractions(users, mails, verificationService);
  }
  /**
   * At the hashing limit everyone gets the same 503, known or not, and never a 500. Broken text in
   * a password is an ordinary bad request.
   */
  @Test
  void aBusyServerAnswersTheSameForEveryAddress() throws Exception {
    known(AccountStatus.ACTIVE);
    org.mockito.Mockito.doThrow(new PasswordHashingBusyException()).when(users).findByEmail(anyString());

    for (String email : List.of(KNOWN, UNKNOWN)) {
      var response = mvc.perform(post("/api/auth/sign-in").contentType(MediaType.APPLICATION_JSON)
          .content("{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD + "\"}")).andReturn().getResponse();
      assertThat(response.getStatus()).isEqualTo(503);
      assertThat(response.getHeader("Retry-After")).isEqualTo("2");
      assertThat(response.getContentAsString()).isEqualTo("{\"error\":\"SERVER_BUSY\"}");
    }
  }

  @Test
  void brokenTextInAPasswordIsABadRequestNotAServerError() throws Exception {
    int status = mvc.perform(post("/api/auth/sign-in").contentType(MediaType.APPLICATION_JSON)
            .content("{\"email\":\"" + KNOWN + "\",\"password\":\"half a pair \\ud800\"}"))
        .andReturn().getResponse().getStatus();
    assertThat(status).isEqualTo(400);
  }
  /** After too many wrong passwords everyone gets the same 429 at the same attempt, known or not. */
  @Test
  void pausesDoNotTellWhetherAnAddressHasAnAccount() throws Exception {
    List<String> histories = new ArrayList<>();
    for (AccountStatus status : AccountStatus.values()) {
      known(status);
      histories.add(historyOfWrongPasswords(KNOWN, newClient()));
    }
    histories.add(historyOfWrongPasswords(UNKNOWN, newClient()));

    assertThat(histories).allSatisfy(h -> assertThat(h).isEqualTo(histories.getFirst()));
    assertThat(histories.getFirst()).startsWith("401 401 401 401 401 429").endsWith("Retry-After 60");
  }

  /** Twenty wrong passwords, then it is like no cookie at all, also from outside. Another device is not affected. */
  @Test
  void aDeviceCookieDoesNotGiveUnlimitedAttempts() throws Exception {
    known(AccountStatus.ACTIVE);
    var cookie = new Cookie(KnownDevices.COOKIE, devices.cookie(table.get(KNOWN)).getValue());
    String client = newClient();
    for (int i = 0; i < 20; i++) {
      assertThat(wrongPassword(KNOWN, client, cookie).getStatus()).isEqualTo(401);
    }

    assertThat(historyOfWrongPasswords(KNOWN, client, cookie)).isEqualTo(historyOfWrongPasswords(KNOWN, newClient()));

    var other = new Cookie(KnownDevices.COOKIE, devices.cookie(table.get(KNOWN)).getValue());
    assertThat(wrongPassword(KNOWN, client, other).getStatus()).isEqualTo(401);
  }

  private MockHttpServletResponse wrongPassword(String email, String client, Cookie... cookies) throws Exception {
    return mvc.perform(post("/api/auth/sign-in").with(request -> {
      request.setRemoteAddr(client);
      request.setCookies(cookies);
      return request;
    }).contentType(MediaType.APPLICATION_JSON)
        .content("{\"email\":\"" + email + "\",\"password\":\"a wrong password\"}")).andReturn().getResponse();
  }

  private String historyOfWrongPasswords(String email, String client, Cookie... cookies) throws Exception {
    var history = new StringBuilder();
    MockHttpServletResponse last = null;
    for (int i = 0; i < 8; i++) {
      last = wrongPassword(email, client, cookies);
      history.append(last.getStatus()).append(' ');
    }
    return history + fingerprint(last) + " Retry-After " + last.getHeader("Retry-After");
  }
}
