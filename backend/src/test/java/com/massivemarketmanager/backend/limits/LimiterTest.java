package com.massivemarketmanager.backend.limits;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class LimiterTest {

  private static final String A = "203.0.113.7";
  private static final String B = "198.51.100.9";
  private final MutableClock clock = new MutableClock();
  private final Limiter limiter = new Limiter(LimitProps.defaults(), clock);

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
}
