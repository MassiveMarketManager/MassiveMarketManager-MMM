package com.massivemarketmanager.backend.limits;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.bucket4j.TimeMeter;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.util.ReflectionTestUtils;

class LimiterTest {

  private static final String A = "203.0.113.7";
  private static final String B = "198.51.100.9";
  private final MutableClock clock = new MutableClock();
  private final Limiter limiter = new Limiter(LimitProps.defaults(), clock::nanos);

  private int allowed(String client, Limit limit, int tries) {
    int n = 0;
    for (int i = 0; i < tries; i++) {
      n += limiter.tryTake(client, limit).isZero() ? 1 : 0;
    }
    return n;
  }

  @Test
  void firstTheBurstThenSlowly() {
    assertThat(allowed(A, Limit.SIGN_IN, 100)).isEqualTo(20);
    assertThat(limiter.tryTake(A, Limit.SIGN_IN)).isEqualTo(Duration.ofSeconds(12)); // 5 a minute
    assertThatThrownBy(() -> limiter.take(A, Limit.SIGN_IN)).isInstanceOf(TooManyAttemptsException.class);
    clock.advance(Duration.ofMinutes(1));
    assertThat(allowed(A, Limit.SIGN_IN, 100)).isEqualTo(5);
    clock.advance(Duration.ofDays(3));
    assertThat(allowed(A, Limit.SIGN_IN, 100)).isEqualTo(20); // never more than the burst
  }

  @Test
  void clientsAndLimitsDoNotAffectEachOther() {
    allowed(A, Limit.SIGN_IN, 100);

    assertThat(allowed(B, Limit.SIGN_IN, 100)).isEqualTo(20);
    assertThat(allowed(A, Limit.VERIFY, 100)).isEqualTo(10);
    assertThat(allowed(A, Limit.SIGN_UP, 100)).isEqualTo(5);
    assertThat(allowed(A, Limit.REFRESH, 100)).isEqualTo(60);
    assertThat(allowed(A, Limit.ALL_REQUESTS, 1000)).isEqualTo(300);
    assertThat(allowed(A, Limit.FAILED_SIGN_IN, 100)).isEqualTo(20);
  }

  @Test
  void clientsWithoutAnAddressShareTenTimesTheLimits() {
    assertThat(allowed(ClientAddress.UNKNOWN, Limit.SIGN_IN, 1000)).isEqualTo(200);
  }

  @Test
  void parallelRequestsCannotTakeMore() throws Exception {
    var count = new AtomicInteger();
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      for (int i = 0; i < 2000; i++) {
        pool.submit(() -> limiter.tryTake(A, Limit.SIGN_IN).isZero() ? count.incrementAndGet() : 0);
      }
    }
    assertThat(count).hasValue(20);
  }

  /** Mail quota: in no period of 24 hours more than burst + refill. */
  @Test
  void signUpsOfEveryoneTogetherAreLimited() {
    int day = 0;
    for (int hour = 0; hour < 24; hour++) {
      for (int i = 0; i < 100; i++) {
        day += limiter.tryTakeSignUp().isZero() ? 1 : 0;
      }
      clock.advance(Duration.ofHours(1));
    }
    assertThat(day).isBetween(35, 40);
  }

  /** An attacker with very many addresses must not use up the memory. */
  @Test
  void theNumberOfRememberedClientsIsBounded() throws Exception {
    for (int i = 0; i < Limiter.MAX_ENTRIES * 2; i++) {
      limiter.tryTake("11." + (i >> 16) + "." + (i >> 8 & 255) + "." + (i & 255), Limit.ALL_REQUESTS);
    }
    Thread.sleep(300); // Caffeine evicts in the background
    assertThat(limiter.rememberedClients()).isLessThanOrEqualTo(Limiter.MAX_ENTRIES + 100L);
  }

  @Test
  @ExtendWith(OutputCaptureExtension.class)
  void theNumberOfRememberedAccountsIsBoundedToo(CapturedOutput output) throws Exception {
    for (long id = 0; id < Limiter.MAX_ENTRIES * 2L; id++) {
      limiter.tryTakeAccount(id);
    }
    Thread.sleep(300);
    assertThat(limiter.rememberedAccounts()).isLessThanOrEqualTo(Limiter.MAX_ENTRIES + 100L);
    assertThat(output.getAll()).contains("(accounts;"); // counters are lost: nobody may overlook that
  }

  /** All of one account, so only the sessions can be too many. */
  @Test
  @ExtendWith(OutputCaptureExtension.class)
  void theNumberOfRememberedSessionsIsBoundedToo(CapturedOutput output) throws Exception {
    for (long id = 0; id < Limiter.MAX_ENTRIES * 2L; id++) {
      limiter.tryTakeSession(id, 1);
    }
    Thread.sleep(300);
    assertThat(limiter.rememberedSessions()).isLessThanOrEqualTo(Limiter.MAX_ENTRIES + 100L);
    assertThat(output.getAll()).contains("(sessions;");
  }

  private static KnownDevices.Device device(String id) {
    return new KnownDevices.Device(1, id, new byte[0], new byte[0]);
  }

  @Test
  @ExtendWith(OutputCaptureExtension.class)
  void theNumberOfRememberedDeviceCookiesIsBoundedToo(CapturedOutput output) throws Exception {
    for (int id = 0; id < Limiter.MAX_DEVICES * 2; id++) {
      limiter.tryTakeDevice(device("cookie-" + id));
    }
    Thread.sleep(300);
    assertThat(limiter.rememberedDevices()).isLessThanOrEqualTo(Limiter.MAX_DEVICES + 100L);
    assertThat(output.getAll()).contains("(device cookies;").doesNotContain("cookie-");
  }

  // ----- sign-ins with a device cookie: one limit per cookie, one for all cookies of the account -----

  private static final int PER_COOKIE = LimitProps.defaults().deviceSignIn().burst();
  private static final int PER_ACCOUNT = LimitProps.defaults().accountSignIn().burst();

  private int allowedOfDevice(String id, int tries) {
    int n = 0;
    for (int i = 0; i < tries; i++) {
      n += limiter.tryTakeDeviceSignIn(device(id)).isZero() ? 1 : 0;
    }
    return n;
  }

  /** What the account has left, measured with cookies that have not been used yet. */
  private int leftOfAccount() {
    int n = 0;
    while (limiter.tryTakeDeviceSignIn(device("unused-" + n)).isZero()) {
      n++;
    }
    return n;
  }

  /** Otherwise one copied cookie could keep the owner's other devices from signing in. */
  @Test
  void beyondItsOwnLimitACookieTakesNothingFromItsAccount() {
    assertThat(allowedOfDevice("a", 1000)).isEqualTo(PER_COOKIE);
    assertThat(limiter.tryTakeDeviceSignIn(device("a"))).isEqualTo(Duration.ofSeconds(12)); // 5 a minute

    assertThat(allowedOfDevice("b", 1)).isEqualTo(1);
    assertThat(leftOfAccount()).isEqualTo(PER_ACCOUNT - PER_COOKIE - 1);
  }

  /** What the account refuses must not use up the cookie: it would be stopped for longer than the account. */
  @Test
  void aCookiePaysNothingWhenItsAccountHasNothingLeft() {
    assertThat(leftOfAccount()).isEqualTo(PER_ACCOUNT);
    assertThat(allowedOfDevice("a", 100)).isZero();

    Rate account = LimitProps.defaults().accountSignIn();
    clock.advance(account.per().multipliedBy(PER_COOKIE).dividedBy(account.refill())); // enough for all of one cookie
    assertThat(allowedOfDevice("a", 100)).isEqualTo(PER_COOKIE);
  }

  @Test
  void aSignInThatIsGivenBackCountsForNeither() {
    for (int i = 0; i < 1000; i++) {
      assertThat(limiter.tryTakeDeviceSignIn(device("a"))).isZero();
      limiter.giveBackDeviceSignIn(device("a"));
    }
    assertThat(leftOfAccount()).isEqualTo(PER_ACCOUNT);
    clock.advance(Duration.ofDays(1));
    assertThat(allowedOfDevice("a", 100)).isEqualTo(PER_COOKIE); // never more than the burst
  }

  @Test
  void parallelSignInsCannotTakeMoreThanTheCookieOrTheAccountHas() throws Exception {
    var ofCookie = new AtomicInteger();
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      for (int i = 0; i < 1000; i++) {
        pool.submit(() -> ofCookie.addAndGet(allowedOfDevice("a", 1)));
      }
    }
    assertThat(ofCookie).hasValue(PER_COOKIE);

    var ofOthers = new AtomicInteger();
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      for (int i = 0; i < 1000; i++) {
        String id = "other-" + i;
        pool.submit(() -> ofOthers.addAndGet(allowedOfDevice(id, 1)));
      }
    }
    assertThat(ofOthers).hasValue(PER_ACCOUNT - PER_COOKIE);
  }

  /** All of one account, so only the cookies can be too many. */
  @Test
  @ExtendWith(OutputCaptureExtension.class)
  void theNumberOfRememberedDeviceSignInsIsBoundedToo(CapturedOutput output) throws Exception {
    for (int id = 0; id < Limiter.MAX_ENTRIES * 2; id++) {
      limiter.tryTakeDeviceSignIn(device("cookie-" + id));
    }
    Thread.sleep(300);
    assertThat(limiter.rememberedDeviceSignIns()).isLessThanOrEqualTo(Limiter.MAX_ENTRIES + 100L);
    assertThat(output.getAll()).contains("(sign-ins of devices;").doesNotContain("cookie-");
  }

  /** Forgotten while the cookie is still valid, its attempts would start again. */
  @Test
  void aUsedUpDeviceCookieIsRememberedAsLongAsItCanLive() {
    for (int i = 0; i < 20; i++) {
      assertThat(limiter.tryTakeDevice(device("a"))).isTrue();
    }
    clock.advance(KnownDevices.LIFETIME.minusSeconds(1));
    assertThat(limiter.isUsedUp(device("a"))).isTrue();
    assertThat(limiter.tryTakeDevice(device("a"))).isFalse();
  }

  private int allowedOfSession(long sessionId, int tries) {
    int n = 0;
    for (int i = 0; i < tries; i++) {
      n += limiter.tryTakeSession(sessionId, 1).isZero() ? 1 : 0;
    }
    return n;
  }

  /** What the account refuses must not use up the session: it would be stopped for longer than the account. */
  @Test
  void aSessionPaysNothingWhenItsAccountHasNothingLeft() {
    for (long session = 1; session <= 6; session++) {
      assertThat(allowedOfSession(session, 100)).isEqualTo(20);
    }
    assertThat(allowedOfSession(7, 100)).isZero();

    clock.advance(Duration.ofSeconds(10)); // 20 of 120 a minute
    assertThat(allowedOfSession(7, 100)).isEqualTo(20);
  }

  @Test
  void theRequestsOfAnAccountHaveALimitOfTheirOwn() {
    int allowed = 0;
    for (int i = 0; i < 1000; i++) {
      allowed += limiter.tryTakeAccount(1L).isZero() ? 1 : 0;
    }
    assertThat(allowed).isEqualTo(300);
    assertThat(limiter.tryTakeAccount(1L)).isEqualTo(Duration.ofMillis(50)); // 1200 a minute
    assertThat(limiter.tryTakeDeviceSignIn(device("a"))).as("signing in again").isZero();
    assertThat(limiter.tryTakeAccount(2L)).as("another account").isZero();
  }

  /** One customer can have 65,536 networks of the size that counts as one client. */
  @Test
  void anIpv6NetworkCannotMultiplyTheLimits() {
    int all = 0;
    for (int i = 0; i < 1000; i++) {
      all += allowed(ClientAddress.key("2001:db8:1:" + Integer.toHexString(i) + "::1"), Limit.SIGN_IN, 1);
    }
    assertThat(all).isEqualTo(4 * 20);
    assertThat(allowed(ClientAddress.key("2001:db8:2:1::1"), Limit.SIGN_IN, 100)).isEqualTo(20);
  }

  /** A single client that is refused must not use up what the rest of its network has. */
  @Test
  void refusedRequestsOfOneClientDoNotCountForItsNetwork() {
    allowed(ClientAddress.key("2001:db8:1:1::1"), Limit.SIGN_IN, 1000);
    assertThat(allowed(ClientAddress.key("2001:db8:1:2::1"), Limit.SIGN_IN, 100)).isEqualTo(20);
  }

  @Test
  void whatIsGivenBackCountsForTheNetworkToo() {
    for (int i = 0; i < 1000; i++) {
      String client = ClientAddress.key("2001:db8:1:" + Integer.toHexString(i % 4) + "::1");
      assertThat(limiter.tryTake(client, Limit.SIGN_IN)).isZero();
      limiter.giveBack(client, Limit.SIGN_IN);
    }
  }

  /** Not the time of day: if somebody sets it back, the limits would stand still until it catches up. */
  @Test
  void inProductionTheTimeNeverGoesBack() {
    var time = (TimeMeter) ReflectionTestUtils.getField(new Limiter(LimitProps.defaults()), "time");
    assertThat(Duration.ofNanos(System.nanoTime() - time.currentTimeNanos()).abs()).isLessThan(Duration.ofMinutes(1));
    var guard = new SignInGuard(limiter, LimitProps.defaults());
    var nanoTime = (LongSupplier) ReflectionTestUtils.getField(guard, "nanoTime");
    assertThat(Duration.ofNanos(System.nanoTime() - nanoTime.getAsLong()).abs()).isLessThan(Duration.ofMinutes(1));
  }
}
