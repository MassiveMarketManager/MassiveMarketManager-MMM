package com.massivemarketmanager.backend.limits;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.massivemarketmanager.backend.user.User;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

class SignInGuardTest {

  private static final String OFFICE = "203.0.113.7";
  private static final String HOME = "198.51.100.9";
  private static final String OWNER = "owner@example.com";
  private final MutableClock clock = new MutableClock();
  private final Limiter limiter = new Limiter(LimitProps.defaults(), clock::nanos);
  private final SignInGuard guard = new SignInGuard(limiter, LimitProps.defaults(), clock::nanos);

  /** Seconds to wait, 0 if the attempt was allowed (and then failed). */
  private long wrongPassword(String client, String email) {
    try {
      guard.start(client, email, true);
      return 0;
    } catch (TooManyAttemptsException e) {
      return e.retryAfterSeconds();
    }
  }

  @Test
  void fiveFreeAttemptsThenGrowingPausesUpToADay() {
    for (int i = 0; i < 5; i++) {
      assertThat(wrongPassword(OFFICE, OWNER)).isZero();
    }
    List<Long> pauses = new ArrayList<>();
    for (int i = 0; i < 7; i++) {
      long wait = wrongPassword(OFFICE, OWNER);
      pauses.add(wait / 60);
      clock.advance(Duration.ofSeconds(wait - 1));
      assertThat(wrongPassword(OFFICE, OWNER)).isEqualTo(1); // still paused, and not any longer
      clock.advance(Duration.ofSeconds(1));
      assertThat(wrongPassword(OFFICE, OWNER)).isZero();
    }
    assertThat(pauses).containsExactly(1L, 5L, 15L, 60L, 240L, 1440L, 1440L);
  }

  @Test
  void parallelGuessesGetOnlyTheFreeAttempts() throws Exception {
    var allowed = new AtomicInteger();
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      for (int i = 0; i < 500; i++) {
        pool.submit(() -> wrongPassword(OFFICE, OWNER) == 0 ? allowed.incrementAndGet() : 0);
      }
    }
    assertThat(allowed).hasValue(5);
  }

  @Test
  void otherAddressesAndOtherClientsAreNotPaused() {
    for (int i = 0; i < 10; i++) {
      wrongPassword(OFFICE, OWNER);
    }
    assertThat(wrongPassword(OFFICE, "colleague@example.com")).isZero();
    assertThat(wrongPassword(HOME, OWNER)).isZero();
  }

  /** One password tried on many addresses. */
  @Test
  void aClientHasABudgetOfWrongPasswordsOverAllAddresses() {
    int allowed = 0;
    for (int i = 0; i < 100; i++) {
      allowed += wrongPassword(OFFICE, "user" + i + "@example.com") == 0 ? 1 : 0;
    }
    assertThat(allowed).isEqualTo(20);
    clock.advance(Duration.ofHours(1));
    allowed = 0;
    for (int i = 100; i < 200; i++) {
      allowed += wrongPassword(OFFICE, "user" + i + "@example.com") == 0 ? 1 : 0;
    }
    assertThat(allowed).isEqualTo(10);
  }

  /** A forgotten script with one wrong password must not lock out the whole office. */
  @Test
  void attemptsDuringAPauseDoNotUseUpTheBudgetOfTheClient() {
    for (int i = 0; i < 1000; i++) {
      wrongPassword(OFFICE, "forgotten-script@example.com");
    }
    assertThat(wrongPassword(OFFICE, OWNER)).isZero();
  }

  /** Refused by the budget: no password was checked, so the pair must not be punished either. */
  @Test
  void anAttemptRefusedByTheBudgetDoesNotCountForTheAddress() {
    for (int i = 0; i < 20; i++) {
      wrongPassword(OFFICE, "user" + i + "@example.com");
    }
    for (int i = 0; i < 50; i++) {
      assertThat(wrongPassword(OFFICE, OWNER)).isEqualTo(360); // the budget: 10 an hour
    }
    clock.advance(Duration.ofHours(1));
    for (int i = 0; i < 5; i++) {
      assertThat(wrongPassword(OFFICE, OWNER)).isZero();
    }
  }

  @Test
  void theRightPasswordClearsTheCountAndGivesTheAttemptBack() {
    for (int round = 0; round < 5; round++) {
      for (int i = 0; i < 3; i++) {
        assertThat(wrongPassword(OFFICE, OWNER)).isZero();
      }
      guard.start(OFFICE, OWNER, true).succeeded(1L);
    }
    int left = 0;
    while (limiter.tryTake(OFFICE, Limit.FAILED_SIGN_IN).isZero()) {
      left++;
    }
    assertThat(left).isEqualTo(20 - 15);
  }

  /** Otherwise an attacker's own account would make attempts free of charge. */
  @Test
  void onlyFiveSuccessesPerAccountAndHourGiveTheAttemptBack() {
    int allowed = 0;
    for (int i = 0; i < 100; i++) {
      try {
        guard.start(OFFICE, "attacker@example.com", true).succeeded(66L);
        allowed++;
      } catch (TooManyAttemptsException _) {
        break;
      }
    }
    assertThat(allowed).isEqualTo(25);
  }

  /** 503: nothing was checked, nothing is counted. */
  @Test
  void aBusyServerCountsNothing() {
    for (int i = 0; i < 100; i++) {
      guard.start(OFFICE, OWNER, true).undo();
    }
    for (int i = 0; i < 5; i++) {
      assertThat(wrongPassword(OFFICE, OWNER)).isZero();
    }
    assertThat(wrongPassword(OFFICE, OWNER)).isPositive();
  }

  /** D10: nobody else can lock the owner out, not even from the same network. */
  @Test
  void aKnownDeviceIsNotAffectedByWrongPasswordsOfOthers() {
    for (int i = 0; i < 100; i++) {
      wrongPassword(OFFICE, OWNER);
      wrongPassword(OFFICE, "user" + i + "@example.com");
    }
    assertThat(wrongPassword(OFFICE, OWNER)).isPositive();

    guard.startKnown(cookie(), OFFICE, OWNER).succeeded(1L);
  }

  /** 503: nothing counts, neither for the cookie, nor for the account, nor as a wrong password. */
  @Test
  void aBusyServerGivesTheAttemptOfAKnownDeviceBack() {
    var device = cookie();
    for (int i = 0; i < 100; i++) {
      assertThat(limiter.tryTakeDeviceSignIn(device)).isZero();
      guard.startKnown(device, OFFICE, OWNER).undo();
    }
    assertThat(signInsLeftOfAccount()).isEqualTo(LimitProps.defaults().accountSignIn().burst());
    assertThat(wrongPasswordsWith(device, 100)).isEqualTo(20 + 5);
  }

  /** Measured with cookies that have not been used yet, so only the limit of the account can end this. */
  private int signInsLeftOfAccount() {
    int left = 0;
    while (limiter.tryTakeDeviceSignIn(cookie()).isZero()) {
      left++;
    }
    return left;
  }

  // ----- wrong passwords with one device cookie -----

  private final KnownDevices devices = new KnownDevices("dGhlIHNlY3JldCBvZiB0aGUgdGVzdHMsIDMyIGJ5dGVzIQ==", clock);

  /** A new one for the owner's account. */
  private KnownDevices.Device cookie() {
    return devices.read(devices.issue(User.builder().id(1L).email(OWNER).passwordHash("hash").build()));
  }

  /** How many of the attempts are allowed. */
  private int wrongPasswordsWith(KnownDevices.Device device, int tries) {
    int allowed = 0;
    for (int i = 0; i < tries; i++) {
      try {
        guard.startKnown(device, OFFICE, OWNER);
        allowed++;
      } catch (TooManyAttemptsException _) {
        // not allowed
      }
    }
    return allowed;
  }

  @Test
  void afterTwentyWrongPasswordsACookieCountsLikeNoneForGood() {
    var device = cookie();
    assertThat(wrongPasswordsWith(device, 20)).isEqualTo(20);
    assertThat(limiter.isUsedUp(device)).isTrue();
    assertThat(wrongPasswordsWith(device, 100)).as("the ordinary free attempts").isEqualTo(5);
    assertThat(wrongPassword(OFFICE, OWNER)).as("the ordinary pause").isEqualTo(60);

    clock.advance(Duration.ofDays(100));
    assertThat(wrongPasswordsWith(device, 100)).isEqualTo(5);
  }

  @Test
  void anotherCookieOfTheAccountKeepsItsAttempts() {
    wrongPasswordsWith(cookie(), 100);

    assertThat(wrongPassword(OFFICE, OWNER)).isPositive();
    assertThat(wrongPasswordsWith(cookie(), 100)).isEqualTo(20);
  }

  @Test
  void parallelGuessesWithOneCookieGetNoMore() throws Exception {
    var device = cookie();
    var allowed = new AtomicInteger();
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      for (int i = 0; i < 500; i++) {
        pool.submit(() -> allowed.addAndGet(wrongPasswordsWith(device, 1)));
      }
    }
    assertThat(allowed).hasValue(20 + 5);
  }

  @Test
  void theRightPasswordGivesOnlyItsOwnAttemptOfTheCookieBack() {
    var device = cookie();
    assertThat(wrongPasswordsWith(device, 19)).isEqualTo(19);
    for (int i = 0; i < 100; i++) {
      guard.startKnown(device, OFFICE, OWNER).succeeded(1L);
    }
    assertThat(limiter.isUsedUp(device)).isFalse();
    assertThat(wrongPasswordsWith(device, 1)).isEqualTo(1);
    assertThat(limiter.isUsedUp(device)).isTrue();
  }

  /** Parallel requests have used the cookie up after RequestLimitFilter had counted this one. */
  @Test
  void anAttemptThatComesTooLateForTheCookieIsPaidByTheClient() {
    var device = cookie();
    wrongPasswordsWith(device, 20);
    for (int i = 0; i < 5; i++) {
      assertThat(limiter.tryTakeDeviceSignIn(device)).isZero();
      guard.startKnown(device, OFFICE, OWNER);
    }

    int ofCookie = 0;
    while (limiter.tryTakeDeviceSignIn(device).isZero()) {
      ofCookie++;
    }
    assertThat(ofCookie).isEqualTo(LimitProps.defaults().deviceSignIn().burst());
    int ofClient = 0;
    while (limiter.tryTake(OFFICE, Limit.SIGN_IN).isZero()) {
      ofClient++;
    }
    assertThat(signInsLeftOfAccount()).isEqualTo(LimitProps.defaults().accountSignIn().burst() - ofCookie);
    assertThat(ofClient).isEqualTo(20 - 5);
  }

  // ----- a whole IPv6 network -----

  /** One of the 65,536 clients of a /48. */
  private static String v6(int network, int client) {
    return ClientAddress.key("2001:db8:" + Integer.toHexString(network) + ":" + Integer.toHexString(client) + "::1");
  }

  /** Every attempt from another client of the network. */
  private void wrongPasswordsOfNetwork(int count) {
    for (int i = 0; i < count; i++) {
      assertThat(wrongPassword(v6(1, 1000 + i), OWNER)).isZero();
    }
  }

  @Test
  void anIpv6NetworkGetsTwentyAttemptsThenTheSamePauses() {
    wrongPasswordsOfNetwork(20);
    List<Long> pauses = new ArrayList<>();
    for (int i = 0; i < 7; i++) {
      long wait = wrongPassword(v6(1, i), OWNER);
      pauses.add(wait / 60);
      clock.advance(Duration.ofSeconds(wait - 1));
      assertThat(wrongPassword(v6(1, 100 + i), OWNER)).isEqualTo(1);
      clock.advance(Duration.ofSeconds(1));
      assertThat(wrongPassword(v6(1, 200 + i), OWNER)).isZero();
    }
    assertThat(pauses).containsExactly(1L, 5L, 15L, 60L, 240L, 1440L, 1440L);

    assertThat(wrongPassword(v6(2, 1), OWNER)).as("another network").isZero();
    assertThat(wrongPassword(v6(1, 1), "colleague@example.com")).as("another address").isZero();
    guard.startKnown(cookie(), v6(1, 1), OWNER).succeeded(1L);
  }

  @Test
  void aSingleIpv6ClientStillGetsFive() {
    for (int i = 0; i < 5; i++) {
      assertThat(wrongPassword(v6(1, 1), OWNER)).isZero();
    }
    assertThat(wrongPassword(v6(1, 1), OWNER)).isEqualTo(60);
    assertThat(wrongPassword(v6(1, 2), OWNER)).isZero();
  }

  @Test
  void parallelGuessesFromManyClientsOfANetworkGetOnlyTwenty() throws Exception {
    var allowed = new AtomicInteger();
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      for (int i = 0; i < 500; i++) {
        String client = v6(1, i);
        pool.submit(() -> wrongPassword(client, OWNER) == 0 ? allowed.incrementAndGet() : 0);
      }
    }
    assertThat(allowed).hasValue(20);
  }

  /** IPv4 has no such network: neighbours are different customers. */
  @Test
  void ipv4ClientsDoNotCountTogether() {
    for (int i = 1; i <= 100; i++) {
      assertThat(wrongPassword("203.0.113." + i, OWNER)).isZero();
    }
  }

  @Test
  void whatTheNetworkRefusesCountsNeitherForTheClientNorForItsBudget() {
    List<SignInGuard.Attempt> others = new ArrayList<>();
    for (int i = 0; i < 20; i++) {
      others.add(guard.start(v6(1, 1000 + i), OWNER, true));
    }
    for (int i = 0; i < 50; i++) {
      assertThat(wrongPassword(v6(1, 1), OWNER)).isEqualTo(60);
    }
    others.forEach(SignInGuard.Attempt::undo);

    for (int i = 0; i < 5; i++) {
      assertThat(wrongPassword(v6(1, 1), OWNER)).isZero();
    }
    int left = 0;
    while (limiter.tryTake(v6(1, 1), Limit.FAILED_SIGN_IN).isZero()) {
      left++;
    }
    assertThat(left).isEqualTo(20 - 5);
  }

  @Test
  void whatTheClientOrItsBudgetRefusesDoesNotCountForTheNetwork() {
    for (int i = 0; i < 100; i++) {
      wrongPassword(v6(1, 1), OWNER); // 5 are allowed
    }
    for (int i = 0; i < 20; i++) {
      wrongPassword(v6(1, 2), "user" + i + "@example.com");
    }
    for (int i = 0; i < 50; i++) {
      assertThat(wrongPassword(v6(1, 2), OWNER)).isEqualTo(360); // the budget: 10 an hour
    }

    wrongPasswordsOfNetwork(15);
    assertThat(wrongPassword(v6(1, 3), OWNER)).isEqualTo(60);
  }

  @Test
  void theRightPasswordGivesOnlyItsOwnAttemptOfTheNetworkBack() {
    wrongPasswordsOfNetwork(19);
    for (int i = 0; i < 10; i++) {
      guard.start(v6(1, 1), OWNER, true).succeeded(1L);
    }
    assertThat(wrongPassword(v6(1, 2), OWNER)).isZero();
    assertThat(wrongPassword(v6(1, 3), OWNER)).isEqualTo(60);
  }

  /** The owner signs in while others are guessing: together they still get no more than twenty. */
  @Test
  void aSuccessDuringTheFirstPauseGivesNoExtraGuess() {
    wrongPasswordsOfNetwork(10);
    var owner = guard.start(v6(1, 1), OWNER, true);
    for (int i = 0; i < 9; i++) {
      assertThat(wrongPassword(v6(1, 10 + i), OWNER)).isZero();
    }
    assertThat(wrongPassword(v6(1, 2), OWNER)).isEqualTo(60);

    owner.succeeded(1L);

    assertThat(wrongPassword(v6(1, 3), OWNER)).as("the twentieth wrong one").isZero();
    assertThat(wrongPassword(v6(1, 4), OWNER)).isEqualTo(60);
  }

  /** The pause belongs to a later attempt of somebody else, so a slow one that ends now must not lift it. */
  @Test
  void givingAnEarlierAttemptBackDoesNotEndThePauseOfALaterOne() {
    var slow = guard.start(v6(1, 1), OWNER, true);
    var slower = guard.start(v6(1, 2), OWNER, true);
    wrongPasswordsOfNetwork(18);
    clock.advance(Duration.ofMinutes(1));
    assertThat(wrongPassword(v6(1, 3), OWNER)).isZero();
    clock.advance(Duration.ofMinutes(5));
    assertThat(wrongPassword(v6(1, 4), OWNER)).isZero(); // number 22
    assertThat(wrongPassword(v6(1, 5), OWNER)).isEqualTo(900);

    slow.undo();
    assertThat(wrongPassword(v6(1, 5), OWNER)).as("the pause after 21").isEqualTo(300);
    slower.succeeded(1L);
    assertThat(wrongPassword(v6(1, 5), OWNER)).as("the pause after 20").isEqualTo(60);
  }

  /** Otherwise somebody who signs in every day would never get rid of old wrong passwords. */
  @Test
  void aSuccessDoesNotKeepTheCountOfTheNetworkAlive() {
    wrongPasswordsOfNetwork(19);
    clock.advance(Duration.ofHours(47));
    guard.start(v6(1, 1), OWNER, true).succeeded(1L);
    clock.advance(Duration.ofHours(1));

    wrongPasswordsOfNetwork(20);
  }

  /** What is refused during a pause costs nothing, so the others in the office keep their sign-ins. */
  @Test
  void aForgottenScriptDoesNotUseUpTheSignInsOfItsOffice() {
    for (int i = 0; i < 1000; i++) {
      assertThat(limiter.tryTake(OFFICE, Limit.SIGN_IN)).isZero(); // counted before the guard is asked
      wrongPassword(OFFICE, "forgotten-script@example.com");
    }
  }

  /** Otherwise the cookie of an attacker's own account would pay for attempts on others. */
  @Test
  void aCookieForAnotherAccountDoesNotSpareTheClient() {
    for (int i = 0; i < 20; i++) {
      guard.start(OFFICE, "user" + i + "@example.com", false).undo();
    }
    assertThatThrownBy(() -> guard.start(OFFICE, OWNER, false)).isInstanceOf(TooManyAttemptsException.class);
    assertThat(limiter.tryTake(OFFICE, Limit.SIGN_IN)).isPositive();

    while (limiter.tryTake("198.51.100.1", Limit.ALL_REQUESTS).isZero()) {
      // use them up
    }
    assertThatThrownBy(() -> guard.start("198.51.100.1", OWNER, false)).isInstanceOf(TooManyAttemptsException.class);
  }

  @Test
  @ExtendWith(OutputCaptureExtension.class)
  void theNumberOfRememberedPairsIsBounded(CapturedOutput output) throws Exception {
    for (int i = 0; i < SignInGuard.MAX_PAIRS * 2; i++) {
      guard.start(ClientAddress.UNKNOWN, "user" + i + "@example.com", true); // has no budget that would end this
    }
    Thread.sleep(300);
    assertThat(guard.rememberedPairs()).isLessThanOrEqualTo(SignInGuard.MAX_PAIRS + 100L);
    assertThat(output.getAll()).contains("(pauses;");
  }

  /** Otherwise nobody would notice that somebody is guessing. Without the address. */
  @Test
  @ExtendWith(OutputCaptureExtension.class)
  void thePauseIsLogged(CapturedOutput output) {
    for (int i = 0; i < 6; i++) {
      wrongPassword(OFFICE, OWNER);
    }
    assertThat(output.getAll()).containsOnlyOnce("Sign-in paused after repeated wrong passwords").doesNotContain(OWNER);
  }

  @Test
  void theCountStartsAgainAfterTwoDaysWithoutAttempts() {
    for (int i = 0; i < 4; i++) {
      wrongPassword(OFFICE, OWNER);
    }
    clock.advance(Duration.ofHours(48));
    for (int i = 0; i < 5; i++) {
      assertThat(wrongPassword(OFFICE, OWNER)).isZero();
    }
  }

  /** Without client addresses the pair is just the account: long pauses would lock owners out. */
  @Test
  void withoutAClientAddressPausesStayShortAndThereIsNoBudget() {
    for (int i = 0; i < 5; i++) {
      wrongPassword(ClientAddress.UNKNOWN, OWNER);
    }
    for (int i = 0; i < 10; i++) {
      assertThat(wrongPassword(ClientAddress.UNKNOWN, OWNER)).isEqualTo(60);
      clock.advance(Duration.ofMinutes(1));
      assertThat(wrongPassword(ClientAddress.UNKNOWN, OWNER)).isZero();
    }
    for (int i = 0; i < 100; i++) {
      assertThat(wrongPassword(ClientAddress.UNKNOWN, "user" + i + "@example.com")).isZero();
    }
  }
}
