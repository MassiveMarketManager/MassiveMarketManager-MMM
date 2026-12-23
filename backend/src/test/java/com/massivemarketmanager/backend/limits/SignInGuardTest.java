package com.massivemarketmanager.backend.limits;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class SignInGuardTest {

  private static final String OFFICE = "203.0.113.7";
  private static final String HOME = "198.51.100.9";
  private static final String OWNER = "owner@example.com";
  private final MutableClock clock = new MutableClock();
  private final Limiter limiter = new Limiter(LimitProps.defaults(), clock);
  private final SignInGuard guard = new SignInGuard(limiter, LimitProps.defaults(), clock);

  /** Seconds to wait, 0 if the attempt was allowed (and then failed). */
  private long wrongPassword(String client, String email) {
    try {
      guard.start(client, email, null);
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
      guard.start(OFFICE, OWNER, null).succeeded(1L);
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
        guard.start(OFFICE, "attacker@example.com", null).succeeded(66L);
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
      guard.start(OFFICE, OWNER, null).undo();
    }
    for (int i = 0; i < 5; i++) {
      assertThat(wrongPassword(OFFICE, OWNER)).isZero();
    }
    assertThat(wrongPassword(OFFICE, OWNER)).isPositive();
  }

  /** D10: nobody else can lock the owner out, not even from the same network. */
  @Test
  void aKnownDeviceIsNotAffectedByOthersButHasALimitOfItsOwn() {
    for (int i = 0; i < 100; i++) {
      wrongPassword(OFFICE, OWNER);
      wrongPassword(OFFICE, "user" + i + "@example.com");
    }
    assertThat(wrongPassword(OFFICE, OWNER)).isPositive();

    for (int i = 0; i < 10; i++) {
      guard.start(OFFICE, OWNER, 1L);
    }
    assertThatThrownBy(() -> guard.start(OFFICE, OWNER, 1L)).isInstanceOf(TooManyAttemptsException.class);
    guard.start(OFFICE, "other@example.com", 2L); // per account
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
