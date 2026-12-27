package com.massivemarketmanager.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;

import com.massivemarketmanager.backend.PostgresContainers;
import com.massivemarketmanager.backend.PostgresTestDatabase;
import com.massivemarketmanager.backend.auth.AccessTokens.Subject;
import com.massivemarketmanager.backend.auth.TokenService.Tokens;
import com.massivemarketmanager.backend.config.PasswordConfig;
import com.massivemarketmanager.backend.limits.KnownDevices;
import com.massivemarketmanager.backend.limits.LimitConfig;
import com.massivemarketmanager.backend.limits.Limiter;
import com.massivemarketmanager.backend.limits.MutableClock;
import com.massivemarketmanager.backend.limits.SignInGuard;
import com.massivemarketmanager.backend.security.JwtTokenFilter;
import com.massivemarketmanager.backend.security.SecurityLog;
import com.massivemarketmanager.backend.user.AccountStatus;
import com.massivemarketmanager.backend.user.User;
import com.massivemarketmanager.backend.user.UserMapperImpl;
import com.massivemarketmanager.backend.user.UserRepository;
import jakarta.security.auth.message.AuthException;
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.event.EventListener;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Sessions and refresh tokens (#103) with the real statements, transactions and settings
 * (application.properties); only the time is moved by the test.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import({TokenServiceImpl.class, AccessTokens.class, RefreshTokenSigner.class, AuthService.class,
    VerificationService.class, PasswordBlocklist.class, UserMapperImpl.class, PasswordConfig.class, LimitConfig.class, Limiter.class,
    SignInGuard.class, KnownDevices.class, PublicSignUp.class})
@TestPropertySource(locations = "file:src/main/resources/application.properties",
    properties = "security.jwt.secret=" + SessionsPostgresTest.SECRET)
@ExtendWith(OutputCaptureExtension.class)
class SessionsPostgresTest extends PostgresTestDatabase {

  static final String SECRET = "dGhlIHNlY3JldCBvZiB0aGUgdGVzdHMsIDMyIGJ5dGVzIQ==";
  private static final String OK = "OK";
  private static final String REFUSED = "INVALID_REFRESH_TOKEN";
  private static final String REPEATED = "REFRESH_TOKEN_ALREADY_EXCHANGED";
  private static final Duration LIFETIME = Duration.ofHours(4);
  private static final Duration INACTIVITY = Duration.ofHours(1);

  @TestConfiguration
  static class Parts {
    @Bean
    MutableClock clock() {
      return new MutableClock();
    }

    @Bean
    Alarms alarms() {
      return new Alarms();
    }
  }

  /** Listens like #171 will. */
  static class Alarms {
    final List<RefreshTokenReused> received = new CopyOnWriteArrayList<>();

    @EventListener
    void on(RefreshTokenReused event) {
      received.add(event);
    }

    long of(User user) {
      return received.stream().filter(e -> e.userId().equals(user.getId())).count();
    }
  }

  @Autowired TokenServiceImpl service;
  @Autowired AccessTokens accessTokens;
  @Autowired RefreshTokenSigner refreshTokenSigner;
  @Autowired AuthService authService;
  @Autowired VerificationService verificationService;
  @Autowired EmailVerificationTokenRepository links;
  @Autowired UserRepository users;
  @Autowired TransactionTemplate transactions;
  @Autowired JdbcTemplate jdbc;
  @Autowired MutableClock clock;
  @Autowired Alarms alarms;

  @MockitoBean AuthMailOutbox mails;
  @MockitoBean PwnedPasswords pwned; // no network in tests
  @MockitoSpyBean PasswordEncoder encoder;

  private final ExecutorService pool = Executors.newCachedThreadPool();

  @AfterEach
  void stopThreads() {
    pool.shutdownNow();
  }

  // ----- helpers -----

  private User account() {
    return users.save(User.builder().email("session-" + System.nanoTime() + "@example.com").passwordHash("checked")
        .accountStatus(AccountStatus.ACTIVE).build());
  }

  private Tokens signIn(User user) {
    return service.startSession(user).orElseThrow();
  }

  /** Must be asked while the access token is still valid. */
  private Subject subject(Tokens tokens) {
    return accessTokens.subject(tokens.access().token()).orElseThrow();
  }

  private Tokens refresh(Tokens tokens) throws AuthException {
    return service.refresh(tokens.refreshToken(), 0);
  }

  /** "OK" or the error code. */
  private String outcome(String refreshToken) {
    try {
      service.refresh(refreshToken, 0);
      return OK;
    } catch (AuthException e) {
      return e.getMessage();
    }
  }

  private String outcome(Tokens tokens) {
    return outcome(tokens.refreshToken());
  }

  private boolean isLive(Subject session) {
    return service.findSignedIn(session).isPresent();
  }

  /** Whether a request with this access token is let in, through the real filter. */
  private boolean isAccepted(String accessToken) throws Exception {
    var request = new MockHttpServletRequest("GET", "/api/users/me");
    request.addHeader("Authorization", "Bearer " + accessToken);
    try {
      new JwtTokenFilter(accessTokens, service, new SecurityLog(clock))
          .doFilter(request, new MockHttpServletResponse(), new MockFilterChain());
      return SecurityContextHolder.getContext().getAuthentication() != null;
    } finally {
      SecurityContextHolder.clearContext();
    }
  }

  private long openSessions(User user) {
    return jdbc.queryForObject("select count(*) from sessions where user_id = ? and ended_at is null", Long.class,
        user.getId());
  }

  private long tokensNotExchanged(User user) {
    return jdbc.queryForObject("select count(*) from refresh_token t join sessions s on s.id = t.session_id "
        + "where s.user_id = ? and t.exchanged_at is null", Long.class, user.getId());
  }

  private void setStatus(User user, AccountStatus status) {
    jdbc.update("update users set account_status = ? where id = ?", status.name(), user.getId());
  }

  /**
   * As #220 will do it: both in one transaction. The sessions first, so that the lock on the user has to
   * come from endAllSessions; the other way round the update of the password would already hold it.
   */
  private void changePassword(User user) {
    transactions.executeWithoutResult(s -> {
      service.endAllSessions(user.getId());
      jdbc.update("update users set password_hash = 'changed' where id = ?", user.getId());
    });
  }

  private void endAll(User user) {
    transactions.executeWithoutResult(s -> service.endAllSessions(user.getId()));
  }

  // ----- exchange -----

  @Test
  void aRefreshExchangesTheTokenAndOnlyDigestsAreStored() throws Exception {
    var user = account();
    var first = signIn(user);

    var second = refresh(first);

    assertThat(second.refreshToken()).isNotEqualTo(first.refreshToken());
    assertThat(subject(second)).isEqualTo(subject(first));
    assertThat(second.user().getEmail()).isEqualTo(user.getEmail()); // loaded, for the answer
    assertThat(jdbc.queryForList("select t.token_hash from refresh_token t join sessions s on s.id = t.session_id "
        + "where s.user_id = ?", String.class, user.getId())).containsExactlyInAnyOrder(
        SecureTokens.sha256Hex(first.refreshToken()), SecureTokens.sha256Hex(second.refreshToken()));
    assertThat(tokensNotExchanged(user)).isEqualTo(1);
    assertThat(outcome(second)).isEqualTo(OK);
  }

  @Test
  void everyDeviceHasASessionOfItsOwn() throws Exception {
    var user = account();
    var phone = signIn(user);
    var laptop = signIn(user);

    refresh(phone);

    assertThat(subject(phone).sessionId()).isNotEqualTo(subject(laptop).sessionId());
    assertThat(isLive(subject(phone))).isTrue();
    assertThat(isLive(subject(laptop))).isTrue();
    assertThat(outcome(laptop)).isEqualTo(OK);
  }

  @Test
  void aSessionIsOnlyValidForItsOwnUser() {
    var session = subject(signIn(account()));
    var other = subject(signIn(account()));

    assertThat(isLive(new Subject(other.userId(), session.sessionId()))).isFalse();
    assertThat(isLive(session)).as("control").isTrue();
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 3, 10})
  void aTokenExchangedAMomentAgoIsOnlyRefused(int seconds) throws Exception {
    var user = account();
    var first = signIn(user);
    var second = refresh(first);
    clock.advance(Duration.ofSeconds(seconds));

    assertThat(outcome(first)).isEqualTo(REPEATED);

    assertThat(alarms.of(user)).isZero();
    assertThat(isLive(subject(second))).isTrue();
    assertThat(outcome(second)).isEqualTo(OK);
  }

  @ParameterizedTest
  @ValueSource(ints = {11, 1200})
  void aTokenUsedAgainLaterEndsAllSessionsOfTheUser(int seconds, CapturedOutput output) throws Exception {
    var user = account();
    var stolen = signIn(user);
    var otherDevice = signIn(user);
    var otherUser = signIn(account());
    var sessions = List.of(subject(stolen), subject(otherDevice));
    var notInvolved = subject(otherUser);
    var latest = refresh(stolen);
    clock.advance(Duration.ofSeconds(seconds));

    assertThat(outcome(stolen)).isEqualTo(REFUSED);

    assertThat(sessions).noneMatch(this::isLive);
    assertThat(outcome(latest)).isEqualTo(REFUSED);
    assertThat(outcome(otherDevice)).isEqualTo(REFUSED);
    assertThat(isLive(notInvolved)).isTrue();
    assertThat(outcome(stolen)).isEqualTo(REFUSED); // again: nothing left to end
    assertThat(alarms.of(user)).isEqualTo(1);
    assertThat(output.getAll()).containsOnlyOnce("all sessions of user id " + user.getId() + " were ended")
        .doesNotContain(user.getEmail(), stolen.refreshToken(), SecureTokens.sha256Hex(stolen.refreshToken()));
  }

  /** The token itself has expired by then. That must not be looked at first: its session is still in use. */
  @Test
  void aTokenOlderThanAnHourStillRaisesTheAlarm() throws Exception {
    var user = account();
    var first = signIn(user);
    var latest = first;
    for (int i = 0; i < 10; i++) { // 140 minutes: expired for longer than the clean-up waits
      latest = refresh(latest);
      clock.advance(Duration.ofMinutes(14));
    }
    service.deleteExpiredSessions(); // must keep exchanged tokens of a live session

    assertThat(outcome(first)).isEqualTo(REFUSED);

    assertThat(alarms.of(user)).isEqualTo(1);
    assertThat(openSessions(user)).isZero();
  }

  /** Nobody uses that session any more. Unlike a sign-out, the alarm must not end anything then. */
  @ParameterizedTest
  @ValueSource(ints = {60, 200})
  void anExchangedTokenOfAnInactiveSessionRaisesNoAlarm(int minutes) throws Exception {
    var user = account();
    var exchanged = signIn(user);
    refresh(exchanged);
    clock.advance(Duration.ofMinutes(minutes));
    var otherDevice = signIn(user);

    assertThat(outcome(exchanged)).isEqualTo(REFUSED);

    assertThat(alarms.of(user)).isZero();
    assertThat(isLive(subject(otherDevice))).isTrue();
    assertThat(outcome(otherDevice)).isEqualTo(OK);
  }

  /** 409 would promise the page that its session goes on. */
  @Test
  void aTokenExchangedAMomentAgoIsInvalidOnceItsSessionHasEnded() throws Exception {
    var user = account();
    var first = signIn(user);
    refresh(first);
    clock.advance(Duration.ofSeconds(3));
    assertThat(outcome(first)).as("control").isEqualTo(REPEATED);

    endAll(user);

    assertThat(outcome(first)).isEqualTo(REFUSED);
    assertThat(alarms.of(user)).isZero();
  }

  @Test
  void aTokenOfAnEndedSessionEndsNothing() throws Exception {
    var user = account();
    var exchanged = signIn(user);
    var current = refresh(exchanged);
    service.signOut(current.refreshToken());
    var newSession = signIn(user);
    clock.advance(Duration.ofMinutes(10));

    assertThat(outcome(exchanged)).isEqualTo(REFUSED);
    assertThat(outcome(current)).isEqualTo(REFUSED);
    assertThat(outcome("unknown")).isEqualTo(REFUSED);

    assertThat(isLive(subject(newSession))).isTrue();
    assertThat(alarms.of(user)).isZero();
  }

  // ----- lifetime -----

  /** Refreshed all the time, so only the maximum lifetime can end it. */
  @Test
  void nothingExtendsTheFourHours() throws Exception {
    var tokens = signIn(account());
    var session = subject(tokens);
    Instant end = clock.instant().plus(LIFETIME);
    // Genuine, but valid for longer than its session: what if the server ever issues such a token?
    String tooLong = new AccessTokens(SECRET, "mmm", 6 * 3600, clock)
        .create(session.userId(), session.sessionId(), clock.instant().plus(Duration.ofHours(6))).token();
    for (int i = 0; i < 17; i++) { // 3:58
      clock.advance(Duration.ofMinutes(14));
      tokens = refresh(tokens);
      assertThat(tokens.access().expiresAt()).isBeforeOrEqualTo(end);
    }
    assertThat(tokens.access().expiresAt()).isEqualTo(end);
    assertThat(isAccepted(tooLong)).as("control").isTrue();

    clock.advance(Duration.ofMinutes(2));

    assertThat(outcome(tokens)).isEqualTo(REFUSED);
    assertThat(isAccepted(tooLong)).isFalse();
  }

  @Test
  void anHourWithoutActivityEndsASession() {
    var user = account();
    var tokens = signIn(user);
    var session = subject(tokens);

    clock.advance(INACTIVITY.minusSeconds(1));
    assertThat(isLive(session)).isTrue();
    clock.advance(Duration.ofSeconds(1));

    assertThat(isLive(session)).isFalse();
    assertThat(outcome(tokens)).isEqualTo(REFUSED);
    assertThat(alarms.of(user)).isZero(); // the browser still sends the cookie: nothing was stolen
  }

  /** The page reports 50 minutes without activity: 10 are left, for both tokens. */
  @Test
  void reportedInactivityShortensTheTokens() throws Exception {
    var tokens = signIn(account());
    var session = subject(tokens);
    clock.advance(Duration.ofMinutes(55));

    var next = service.refresh(tokens.refreshToken(), 50 * 60);

    assertThat(next.access().expiresAt()).isEqualTo(clock.instant().plus(Duration.ofMinutes(10)));
    clock.advance(Duration.ofMinutes(10));
    assertThat(isLive(session)).isFalse();
    assertThat(outcome(next)).isEqualTo(REFUSED);
  }

  /** A second tab may know an older activity, or none at all (3600). */
  @ParameterizedTest
  @ValueSource(longs = {50 * 60, 60 * 60})
  void anOlderActivityDoesNotTakeBackANewerOne(long inactiveSeconds) throws Exception {
    var tokens = signIn(account());
    var session = subject(tokens);
    clock.advance(Duration.ofMinutes(50));
    var active = refresh(tokens);
    clock.advance(Duration.ofMinutes(5));

    var next = service.refresh(active.refreshToken(), inactiveSeconds);

    clock.advance(Duration.ofMinutes(54)); // 59 after the newer activity
    assertThat(isLive(session)).isTrue();
    clock.advance(Duration.ofMinutes(1)); // and it extends nothing
    assertThat(isLive(session)).isFalse();
    assertThat(outcome(next)).isEqualTo(REFUSED);
  }

  // ----- signing out, blocked accounts, new password -----

  /** @param seconds since the token was exchanged, or -1 for one that was not */
  @ParameterizedTest
  @ValueSource(ints = {-1, 3, 1200})
  void signingOutEndsAllSessionsOfTheUserAtOnce(int seconds) throws Exception {
    var user = account();
    var here = signIn(user);
    if (seconds >= 0) {
      refresh(here);
      clock.advance(Duration.ofSeconds(seconds));
    }
    var otherDevice = signIn(user);
    var otherUser = signIn(account());
    assertThat(isAccepted(otherDevice.access().token())).as("control").isTrue();

    service.signOut(here.refreshToken());

    assertThat(openSessions(user)).isZero();
    assertThat(isAccepted(otherDevice.access().token())).isFalse();
    assertThat(outcome(otherDevice)).isEqualTo(REFUSED);
    assertThat(isAccepted(otherUser.access().token())).isTrue();
    assertThat(alarms.of(user)).isZero();
  }

  /** The sign-out could not reach the server and is finished later: the other device must not stay signed in. */
  @ParameterizedTest
  @CsvSource({"61, false", "200, false", "239, false", "61, true", "200, true"})
  void aLateSignOutStillEndsTheOtherDevice(int minutes, boolean exchanged) throws Exception {
    var user = account();
    var here = signIn(user);
    var session = subject(here);
    if (exchanged) {
      refresh(here);
    }
    clock.advance(Duration.ofMinutes(minutes - 5));
    var otherDevice = signIn(user);
    clock.advance(Duration.ofMinutes(5));
    assertThat(isLive(session)).as("inactive for too long").isFalse();
    assertThat(isAccepted(otherDevice.access().token())).as("control").isTrue();
    // AuthController signs out only with a cookie that passes this; the service below does not ask.
    assertThat(refreshTokenSigner.read(here.refreshToken())).as("genuine and not expired").isPresent();

    service.signOut(here.refreshToken());

    assertThat(openSessions(user)).isZero();
    assertThat(isAccepted(otherDevice.access().token())).isFalse();
    assertThat(outcome(otherDevice)).isEqualTo(REFUSED);
    assertThat(alarms.of(user)).isZero();
  }

  /** @param seconds after the end */
  @ParameterizedTest
  @ValueSource(ints = {0, 1, 1800})
  void afterTheFourHoursATokenSignsNobodyOut(int seconds) {
    var user = account();
    var old = signIn(user);
    clock.advance(LIFETIME.minusMinutes(5));
    var newer = signIn(user);
    var newSession = subject(newer);
    clock.advance(Duration.ofMinutes(5).plusSeconds(seconds));
    assertThat(refreshTokenSigner.read(old.refreshToken())).as("signed only until the end of the session").isEmpty();

    service.signOut(old.refreshToken());

    assertThat(isLive(newSession)).isTrue();
    assertThat(outcome(newer)).isEqualTo(OK);
  }

  /** @param minutes between the end of the session and the new sign-in */
  @ParameterizedTest
  @ValueSource(ints = {0, 30, 61, 200})
  void signingOutWithATokenThatIsNoLongerValidEndsNothing(int minutes) {
    var user = account();
    var old = signIn(user);
    service.signOut(old.refreshToken());
    clock.advance(Duration.ofMinutes(minutes));
    var newSession = signIn(user);

    assertThatCode(() -> {
      service.signOut(old.refreshToken());
      service.signOut("unknown");
    }).doesNotThrowAnyException();

    assertThat(isLive(subject(newSession))).isTrue();
  }

  @ParameterizedTest
  @EnumSource(value = AccountStatus.class, names = "ACTIVE", mode = EnumSource.Mode.EXCLUDE)
  void anAccountThatIsNotActiveCanDoNothingWithItsTokens(AccountStatus status) throws Exception {
    var user = account();
    var exchanged = signIn(user);
    var current = refresh(exchanged);
    clock.advance(Duration.ofMinutes(5));
    assertThat(isAccepted(current.access().token())).as("control").isTrue();

    setStatus(user, status);

    assertThat(isAccepted(current.access().token())).isFalse();
    assertThat(outcome(current)).isEqualTo(REFUSED);
    assertThat(tokensNotExchanged(user)).isEqualTo(1);
    assertThat(outcome(exchanged)).isEqualTo(REFUSED);
    assertThat(alarms.of(user)).isZero();
    assertThat(service.startSession(user)).isEmpty();
    service.signOut(current.refreshToken()); // still possible, so that nothing revives later
    assertThat(openSessions(user)).isZero();
  }

  /** The time a session ended is that of the first reason. */
  @Test
  void endingAllSessionsTwiceKeepsTheFirstTime() {
    var user = account();
    signIn(user);
    endAll(user);
    var query = "select ended_at from sessions where user_id = ?";
    var first = jdbc.queryForObject(query, java.sql.Timestamp.class, user.getId());
    clock.advance(Duration.ofMinutes(1));

    endAll(user);

    assertThat(jdbc.queryForObject(query, java.sql.Timestamp.class, user.getId())).isEqualTo(first);
  }

  /** Otherwise a caller could set a password in one transaction and end the sessions in another. */
  @Test
  void endingAllSessionsNeedsTheTransactionOfTheCaller() {
    var user = account();
    assertThatThrownBy(() -> service.endAllSessions(user.getId())).isInstanceOf(IllegalTransactionStateException.class);
  }

  /** The one place where a password is set today. */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void confirmingAnAddressSetsThePasswordAndEndsTheSessionsOrNeither(boolean fails) throws Exception {
    var user = account();
    var session = subject(signIn(user));
    setStatus(user, AccountStatus.PENDING);
    var link = VerificationService.newLink(user, TokenPurpose.INVITATION, clock.instant());
    link.setTokenHash(SecureTokens.sha256Hex("link of " + user.getId()));
    links.save(link);
    if (fails) { // the last step of the transaction
      doThrow(new IllegalStateException("no mail")).when(mails).accountActivated(user.getEmail());
    }

    var confirming = (Callable<User>) () ->
        verificationService.verify("link of " + user.getId(), user.getEmail(), "vier Birnen im Schnee");
    if (fails) {
      assertThatThrownBy(confirming::call).hasMessage("no mail");
      setStatus(user, AccountStatus.ACTIVE);
    } else {
      confirming.call();
    }

    assertThat(users.findById(user.getId()).orElseThrow().getPasswordHash().equals("checked")).isEqualTo(fails);
    assertThat(isLive(session)).isEqualTo(fails);
  }

  // ----- clean-up -----

  @Test
  void sessionsAreDeletedWithTheirTokensAnHourAfterTheirEnd() throws Exception {
    var user = account();
    refresh(signIn(user));
    var younger = account();
    clock.advance(Duration.ofMinutes(2));
    signIn(younger);
    clock.advance(LIFETIME.plus(TokenServiceImpl.RETENTION).minusMinutes(1));

    service.deleteExpiredSessions();

    var count = "select count(*) from sessions where user_id = ?";
    assertThat(jdbc.queryForObject(count, Long.class, user.getId())).isZero();
    assertThat(jdbc.queryForObject(count, Long.class, younger.getId())).isEqualTo(1);
    assertThat(jdbc.queryForObject("select count(*) from refresh_token t left join sessions s on s.id = t.session_id "
        + "where s.id is null", Long.class)).isZero();
  }

  // ----- races; only PostgreSQL shows them -----

  /** Runs the tasks at the same moment on separate threads and returns their results. */
  private <T> List<T> atOnce(int count, Callable<T> task) throws Exception {
    CountDownLatch start = new CountDownLatch(1);
    List<Future<T>> futures = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      futures.add(pool.submit(() -> {
        start.await();
        return task.call();
      }));
    }
    start.countDown();
    List<T> results = new ArrayList<>();
    for (Future<T> f : futures) {
      results.add(f.get(60, TimeUnit.SECONDS));
    }
    return results;
  }

  /**
   * Runs {@code first} and, before it is committed, {@code second} on another thread, which has to wait
   * for a row lock of the first one.
   */
  private <T> T whileUncommitted(Runnable first, Callable<T> second) throws Exception {
    return whileUncommitted(first, second, () -> { });
  }

  /** @param then what the first transaction does once the second one is waiting */
  private <T> T whileUncommitted(Runnable first, Callable<T> second, Runnable then) throws Exception {
    Future<T> waiting = transactions.execute(s -> {
      first.run();
      Future<T> f = pool.submit(second);
      try {
        // On another connection: within a transaction pg_stat_activity always shows its first snapshot.
        pool.submit(this::waitUntilBlocked).get();
      } catch (Exception e) {
        throw new AssertionError(e);
      }
      then.run();
      return f;
    });
    return waiting.get(10, TimeUnit.SECONDS);
  }

  private void waitUntilBlocked() {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (jdbc.queryForObject("select count(*) from pg_stat_activity where datname = current_database() "
        + "and wait_event_type = 'Lock'", Long.class) == 0) {
      assertThat(System.nanoTime()).as("the second transaction never waited for the first").isLessThan(deadline);
      Thread.onSpinWait();
    }
  }

  @RepeatedTest(5)
  void ofSimultaneousRefreshesOnlyOneGetsAToken() throws Exception {
    var user = account();
    var tokens = signIn(user);

    var outcomes = atOnce(10, () -> outcome(tokens));

    assertThat(outcomes).containsOnlyOnce(OK);
    assertThat(outcomes).filteredOn(o -> !o.equals(OK)).containsOnly(REPEATED);
    assertThat(tokensNotExchanged(user)).isEqualTo(1);
  }

  @RepeatedTest(5)
  void simultaneousAlarmsCountOnce(CapturedOutput output) throws Exception {
    var user = account();
    var stolen = signIn(user);
    refresh(stolen);
    clock.advance(Duration.ofMinutes(5));

    assertThat(atOnce(10, () -> outcome(stolen))).containsOnly(REFUSED);

    assertThat(openSessions(user)).isZero();
    assertThat(alarms.of(user)).isEqualTo(1);
    assertThat(output.getAll()).containsOnlyOnce("all sessions of user id " + user.getId() + " were ended");
  }

  /** While the alarm waited, the sessions were ended and the owner signed in again. */
  @Test
  void anAlarmDoesNotEndASignInThatIsNewerThanItsSession() throws Exception {
    var user = account();
    var stolen = signIn(user);
    refresh(stolen);
    clock.advance(Duration.ofMinutes(5));
    var newer = new AtomicReference<Tokens>();

    String outcome = whileUncommitted(() -> users.lockById(user.getId()), () -> outcome(stolen), () -> {
      service.endAllSessions(user.getId());
      newer.set(signIn(user));
    });

    assertThat(outcome).isEqualTo(REFUSED);
    assertThat(isLive(subject(newer.get()))).isTrue();
    assertThat(alarms.of(user)).isZero();
  }

  /** The same for a sign-out, in time or late. */
  @ParameterizedTest
  @ValueSource(ints = {5, 61})
  void aSignOutDoesNotEndASignInThatIsNewerThanItsSession(int minutes) throws Exception {
    var user = account();
    var old = signIn(user);
    clock.advance(Duration.ofMinutes(minutes));
    var newer = new AtomicReference<Tokens>();

    whileUncommitted(() -> users.lockById(user.getId()), () -> {
      service.signOut(old.refreshToken());
      return true;
    }, () -> {
      service.endAllSessions(user.getId());
      newer.set(signIn(user));
    });

    assertThat(isLive(subject(newer.get()))).isTrue();
  }

  @Test
  void aRefreshThatIsNotCommittedYetDoesNotSurviveTheEndOfAllSessions() throws Exception {
    var user = account();
    var tokens = signIn(user);
    var next = new AtomicReference<Tokens>();

    whileUncommitted(() -> {
      try {
        next.set(refresh(tokens));
      } catch (AuthException e) {
        throw new AssertionError(e);
      }
    }, () -> {
      endAll(user);
      return true;
    });

    assertThat(openSessions(user)).isZero();
    assertThat(outcome(next.get())).isEqualTo(REFUSED);
  }

  @Test
  void aRefreshDuringTheEndOfAllSessionsGetsNoToken() throws Exception {
    var user = account();
    var tokens = signIn(user);

    String outcome = whileUncommitted(() -> service.endAllSessions(user.getId()), () -> outcome(tokens));

    assertThat(outcome).isEqualTo(REFUSED);
    assertThat(jdbc.queryForObject("select count(*) from refresh_token t join sessions s on s.id = t.session_id "
        + "where s.user_id = ?", Long.class, user.getId())).as("no new one").isEqualTo(1);
    assertThat(tokensNotExchanged(user)).as("the exchange is rolled back").isEqualTo(1);
    assertThat(openSessions(user)).isZero();
  }

  @Test
  void aSignInDuringAPasswordChangeStartsNoSession() throws Exception {
    var user = account();

    Optional<Tokens> signIn = whileUncommitted(() -> changePassword(user), () -> service.startSession(user));

    assertThat(signIn).isEmpty();
    assertThat(openSessions(user)).isZero();
  }

  @Test
  void aSignInThatIsNotCommittedYetDoesNotSurviveAPasswordChange() throws Exception {
    var user = account();

    whileUncommitted(() -> signIn(user), () -> {
      changePassword(user);
      return true;
    });

    assertThat(openSessions(user)).isZero();
  }

  /** Two sign-ins with a hash of older parameters: both upgrade it, only one hash is stored. */
  @Test
  void theLoserOfTwoHashUpgradesIsAskedToTryAgain() throws Exception {
    String password = "the owner's own password";
    var user = account();
    jdbc.update("update users set password_hash = ? where id = ?",
        new Argon2PasswordEncoder(16, 32, 1, 8192, 1).encode(password), user.getId());
    var bothHaveCheckedTheOldHash = new CyclicBarrier(2);
    doAnswer(inv -> {
      bothHaveCheckedTheOldHash.await(20, TimeUnit.SECONDS);
      return inv.callRealMethod();
    }).when(encoder).encode(anyString());
    var device = new AtomicInteger(1);
    Callable<String> signIn = () -> {
      try { // from two addresses: the limits per client are not the subject here
        authService.signIn(new SignInRequestDto(user.getEmail(), password), "203.0.113." + device.getAndIncrement(), null);
        return OK;
      } catch (PasswordHashingBusyException e) {
        return "503";
      }
    };

    assertThat(atOnce(2, signIn)).containsExactlyInAnyOrder(OK, "503");

    assertThat(openSessions(user)).isEqualTo(1);
    assertThat(signIn.call()).isEqualTo(OK); // nothing left to upgrade
    assertThat(openSessions(user)).isEqualTo(2);
  }

  /** The clean-up deletes in one statement for all users: nobody's sign-out may wait for it. */
  @Test
  void endingAllSessionsDoesNotWaitForTheCleanUp() throws Exception {
    var user = account();
    signIn(user); // expired and never ended: the clean-up deletes it
    clock.advance(LIFETIME.plus(TokenServiceImpl.RETENTION).plusMinutes(1));
    var session = subject(signIn(user));

    Future<?> ending = transactions.execute(s -> {
      service.deleteExpiredSessions(); // joins this transaction: not committed yet
      Future<?> f = pool.submit(() -> endAll(user));
      try {
        f.get(5, TimeUnit.SECONDS);
      } catch (Exception e) {
        throw new AssertionError("waited for the clean-up", e);
      }
      return f;
    });

    assertThat(ending).isDone();
    assertThat(isLive(session)).isFalse();
  }

  // ----- migration -----

  /** V8 on a database that is in use: everybody signs in again, nothing else is lost. */
  @Test
  void theMigrationRemovesAllOldTokensAndKeepsTheUsers() throws Exception {
    String name = "before_v8_" + System.nanoTime();
    try (Connection c = connect(jdbcUrl()); var statement = c.createStatement()) {
      statement.execute("create database " + name);
    }
    try (Connection c = connect(jdbcUrl().replaceFirst("(//[^/]+/)[^?]+", "$1" + name));
        var statement = c.createStatement()) {
      PostgresContainers.migrate(c, 7);
      statement.execute("""
          insert into users (account_status, created_at, email, password_hash, user_role, updated_at, version)
            values ('ACTIVE', now(), 'alice@example.com', 'hash', 'USER', now(), 3);
          insert into refresh_token (created_at, expires_at, revoked, token_hash, user_id)
            select now(), now() + interval '30 days', r.revoked, r.hash, u.id
            from users u, (values (false, 'live'), (true, 'revoked')) as r (revoked, hash)""");

      ScriptUtils.executeSqlScript(c, new ClassPathResource("db/migration/V8__sessions.sql"));

      try (var rows = statement.executeQuery("select (select count(*) from refresh_token), "
          + "(select string_agg(email || ' ' || password_hash || ' ' || version, ',') from users), "
          + "(select indisunique from pg_index where indexrelid = 'ux_refresh_token_hash'::regclass), "
          + "to_regclass('ix_refresh_token_hash')")) {
        rows.next();
        assertThat(rows.getInt(1)).isZero();
        assertThat(rows.getString(2)).isEqualTo("alice@example.com hash 3");
        assertThat(rows.getBoolean(3)).isTrue();
        assertThat(rows.getString(4)).isNull();
      }
    }
  }
}
