package com.massivemarketmanager.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.massivemarketmanager.backend.config.PasswordConfig;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

class BoundedPasswordEncoderTest {

  private final ExecutorService pool = Executors.newCachedThreadPool();

  @AfterEach
  void stop() {
    pool.shutdownNow();
  }

  /** Holds every hash until released and records how many ran at the same time. */
  private static class SlowEncoder implements PasswordEncoder {
    final CountDownLatch release = new CountDownLatch(1);
    final AtomicInteger running = new AtomicInteger();
    final AtomicInteger most = new AtomicInteger();

    @Override
    public String encode(CharSequence raw) {
      most.accumulateAndGet(running.incrementAndGet(), Math::max);
      try {
        release.await(10, TimeUnit.SECONDS);
        return "hash";
      } catch (InterruptedException e) {
        throw new IllegalStateException(e);
      } finally {
        running.decrementAndGet();
      }
    }

    @Override
    public boolean matches(CharSequence raw, String encoded) {
      return "hash".equals(encode(raw));
    }
  }

  private static void eventually(java.util.function.BooleanSupplier condition) throws InterruptedException {
    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (!condition.getAsBoolean()) {
      assertThat(System.nanoTime()).as("condition not met in time").isLessThan(end);
      Thread.sleep(5);
    }
  }

  @Test
  void neverRunsMoreHashesAtOnceThanAllowedAndServesTheWaitingOnes() throws Exception {
    var slow = new SlowEncoder();
    var encoder = new BoundedPasswordEncoder(slow, 2, 50, Duration.ofSeconds(10));
    List<Future<Boolean>> results = new ArrayList<>();
    for (int i = 0; i < 20; i++) {
      results.add(pool.submit(() -> encoder.matches("pw", "hash")));
    }
    eventually(() -> slow.running.get() == 2);
    Thread.sleep(100); // time for a third one to slip through, if it could

    slow.release.countDown();

    for (var result : results) {
      assertThat(result.get(5, TimeUnit.SECONDS)).isTrue();
    }
    assertThat(slow.most).hasValue(2);
  }

  /** The waiting line is bounded too, or waiting requests would use up all request threads. */
  @Test
  void refusesAtOnceWhenTheWaitingLineIsFullAndRecoversAfterwards() throws Exception {
    var slow = new SlowEncoder();
    var encoder = new BoundedPasswordEncoder(slow, 1, 0, Duration.ofSeconds(10));
    var first = pool.submit(() -> encoder.encode("pw"));
    eventually(() -> slow.running.get() == 1);

    long started = System.nanoTime();
    assertThatThrownBy(() -> encoder.encode("pw")).isInstanceOf(PasswordHashingBusyException.class);
    assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(2));

    slow.release.countDown();
    assertThat(first.get(5, TimeUnit.SECONDS)).isEqualTo("hash");
    assertThat(encoder.encode("pw")).isEqualTo("hash");
  }

  @Test
  void givesUpAfterTheMaximumWait() throws Exception {
    var slow = new SlowEncoder();
    var encoder = new BoundedPasswordEncoder(slow, 1, 5, Duration.ofMillis(50));
    pool.submit(() -> encoder.encode("pw"));
    eventually(() -> slow.running.get() == 1);

    assertThatThrownBy(() -> encoder.matches("pw", "hash")).isInstanceOf(PasswordHashingBusyException.class);
    slow.release.countDown();
  }

  /** Every wait that ends must be counted out again, or nobody could queue after a while. */
  @Test
  void waitsThatEndedDoNotUseUpTheWaitingLine() throws Exception {
    var slow = new SlowEncoder();
    var encoder = new BoundedPasswordEncoder(slow, 1, 1, Duration.ofMillis(20));
    pool.submit(() -> encoder.encode("pw"));
    eventually(() -> slow.running.get() == 1);

    for (int i = 0; i < 5; i++) {
      assertThatThrownBy(() -> encoder.encode("pw")).isInstanceOf(PasswordHashingBusyException.class);
      assertThat(encoder.waiting()).isZero();
    }
    slow.release.countDown();
  }

  /**
   * First come, first served: whoever just gave a slot back cannot take it again past the waiting
   * ones. Overtaking is a race, hence the warm-up and the repetitions; in order it never fails.
   */
  @Test
  void aNewRequestDoesNotOvertakeAWaitingOne() throws Exception {
    List<String> order = java.util.Collections.synchronizedList(new ArrayList<>());
    var gate = new java.util.concurrent.atomic.AtomicReference<>(new CountDownLatch(0));
    var recording = new PasswordEncoder() {
      @Override
      public String encode(CharSequence raw) {
        order.add(raw.toString());
        if (raw.toString().equals("first")) {
          try {
            gate.get().await(5, TimeUnit.SECONDS);
          } catch (InterruptedException e) {
            throw new IllegalStateException(e);
          }
        }
        return "hash";
      }

      @Override
      public boolean matches(CharSequence raw, String encoded) {
        return true;
      }
    };
    var encoder = new BoundedPasswordEncoder(recording, 1, 5, Duration.ofSeconds(5));
    for (int i = 0; i < 20_000; i++) {
      encoder.encode("warm-up");
    }

    for (int round = 0; round < 30; round++) {
      order.clear();
      gate.set(new CountDownLatch(1));
      var greedy = pool.submit(() -> {
        encoder.encode("first");
        encoder.encode("again");
      });
      eventually(() -> !order.isEmpty());
      var other = pool.submit(() -> encoder.encode("waiting"));
      eventually(() -> encoder.waiting() == 1);
      Thread.sleep(20); // counted, now surely queued
      gate.get().countDown();
      greedy.get(5, TimeUnit.SECONDS);
      other.get(5, TimeUnit.SECONDS);
      assertThat(order).containsExactly("first", "waiting", "again");
    }
  }

  @Test
  void anInterruptedWaitIsRefusedAndKeepsTheInterrupt() throws Exception {
    var slow = new SlowEncoder();
    var encoder = new BoundedPasswordEncoder(slow, 1, 5, Duration.ofSeconds(10));
    pool.submit(() -> encoder.encode("pw"));
    eventually(() -> slow.running.get() == 1);

    Thread.currentThread().interrupt();
    try {
      assertThatThrownBy(() -> encoder.encode("pw")).isInstanceOf(PasswordHashingBusyException.class);
      assertThat(Thread.currentThread().isInterrupted()).isTrue();
    } finally {
      Thread.interrupted();
    }
    slow.release.countDown();
  }

  /** On a virtual thread a hash would block the carrier thread, and with it all other requests. */
  @Test
  void hashesOnPlatformThreadsOfItsOwn() throws Exception {
    var usedThread = new java.util.concurrent.atomic.AtomicReference<Thread>();
    var spying = new SlowEncoder() {
      @Override
      public String encode(CharSequence raw) {
        usedThread.set(Thread.currentThread());
        return "hash";
      }
    };
    var encoder = new BoundedPasswordEncoder(spying, 1, 5, Duration.ofSeconds(5));

    Thread.ofVirtual().start(() -> encoder.encode("pw")).join(5000);

    assertThat(usedThread.get().isVirtual()).isFalse();
    assertThat(usedThread.get().getName()).startsWith("password-hash-");
  }

  /** The CPU stays busy although nobody waits for the result any more: the slot must stay taken. */
  @Test
  void aCallerThatGivesUpDoesNotFreeTheSlotEarly() throws Exception {
    var slow = new SlowEncoder();
    var encoder = new BoundedPasswordEncoder(slow, 1, 0, Duration.ofMillis(50));
    var impatient = Thread.ofVirtual().start(() -> {
      try {
        encoder.encode("pw");
      } catch (PasswordHashingBusyException _) {
        // expected after the interrupt
      }
    });
    eventually(() -> slow.running.get() == 1);
    impatient.interrupt();
    impatient.join(5000);
    assertThat(impatient.isAlive()).isFalse();

    assertThatThrownBy(() -> encoder.encode("pw")).isInstanceOf(PasswordHashingBusyException.class);
    slow.release.countDown();
    eventually(() -> slow.running.get() == 0);
    assertThat(encoder.encode("pw")).isEqualTo("hash");
    assertThat(slow.most).hasValue(1);
  }

  /** While shutting down: refused at once each time, not after waiting for a slot that was lost. */
  @Test
  void aHashThatCannotStartGivesItsSlotBack() {
    var encoder = new BoundedPasswordEncoder(new SlowEncoder(), 1, 5, Duration.ofSeconds(10));
    encoder.close();
    long started = System.nanoTime();
    for (int i = 0; i < 3; i++) {
      assertThatThrownBy(() -> encoder.encode("pw")).isInstanceOf(PasswordHashingBusyException.class);
    }
    assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(3));
  }

  @Test
  void aFailingHashGivesItsSlotBack() {
    var failing = new PasswordEncoder() {
      @Override
      public String encode(CharSequence raw) {
        throw new IllegalStateException("boom");
      }

      @Override
      public boolean matches(CharSequence raw, String encoded) {
        return true;
      }
    };
    var encoder = new BoundedPasswordEncoder(failing, 1, 0, Duration.ofMillis(50));

    assertThatThrownBy(() -> encoder.encode("pw")).hasMessage("boom");
    assertThat(encoder.matches("pw", "x")).isTrue();
  }

  // ----- the encoder the application uses -----

  private final PasswordEncoder real = new PasswordConfig().passwordEncoder(0, 50, Duration.ofSeconds(5));

  @Test
  void usesArgon2idWithTheOwaspParameters() {
    assertThat(real.encode("the owner's own password")).startsWith("$argon2id$v=19$m=19456,t=2,p=1$");
  }

  /** F7: BCrypt refused more than 72 bytes and ignored the rest when checking. */
  @Test
  void longNonLatinPasswordsWorkAndEveryCharacterCounts() {
    String hash = real.encode("я".repeat(128)); // 256 bytes

    assertThat(real.matches("я".repeat(128), hash)).isTrue();
    assertThat(real.matches("я".repeat(127) + "ю", hash)).isFalse();
    assertThat(real.matches("я".repeat(127), hash)).isFalse();
  }

  /** "ä" typed as one character on one device and as "a" plus an accent on another. */
  @Test
  void theSameTextMatchesHoweverTheDeviceEncodesIt() {
    String composed = "Stra\u00dfenb\u00e4ume im Herbst";
    String decomposed = "Stra\u00dfenba\u0308ume im Herbst";

    assertThat(composed).isNotEqualTo(decomposed);
    assertThat(real.matches(decomposed, real.encode(composed))).isTrue();
    assertThat(real.matches(composed, real.encode(decomposed))).isTrue();
  }

  @Test
  void hashesWithOlderParametersAreRecognisedForUpgrade() {
    assertThat(real.upgradeEncoding(new Argon2PasswordEncoder(16, 32, 1, 8192, 1).encode("x"))).isTrue();
    assertThat(real.upgradeEncoding(real.encode("x"))).isFalse();
  }
}
