package com.massivemarketmanager.backend.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import com.massivemarketmanager.backend.auth.RefreshTokenReused;
import com.massivemarketmanager.backend.config.SchedulingConfig;
import com.massivemarketmanager.backend.limits.MutableClock;
import com.massivemarketmanager.backend.security.SecurityLog.Event;
import com.massivemarketmanager.backend.security.SecurityLog.Reason;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/** The format and the counting. Which request causes which event: SecurityLogWebTest, JwtTokenFilterTest. */
class SecurityLogTest {

  private final MutableClock clock = new MutableClock();
  private final SecurityLog log = new SecurityLog(clock);

  @RegisterExtension final SecurityLogLines lines = new SecurityLogLines();

  private static MockHttpServletRequest from(String address) {
    var request = new MockHttpServletRequest();
    request.setRemoteAddr(address);
    return request;
  }

  private void rejected(String address) {
    log.count(Event.ACCESS_TOKEN_REJECTED, Reason.EXPIRED, from(address));
  }

  private static String rejectedLine(String client, long count) {
    return "event=ACCESS_TOKEN_REJECTED outcome=FAILURE reason=EXPIRED user=- session=- client=" + client
        + " count=" + count;
  }

  // ----- format -----

  /** Others read this format: every field, always in this order (docs/backend/security_events.md). */
  @Test
  void everyLineHasAllFieldsInTheSameOrder() {
    clock.advance(Duration.ofMillis(1_999)); // whole seconds, or the length would change from line to line
    log.success(Event.SIGN_IN, 17L, 170L, from("203.0.113.7"));
    log.failure(Event.SIGN_IN, Reason.INVALID_CREDENTIALS, 17L, null, from("2001:db8:1:2:3:4:5:6"));
    log.failure(Event.REGISTRATION, Reason.ERROR, null, null, from("10.0.0.5"));

    assertThat(lines.all()).containsExactly(
        "at=2027-01-01T00:00:01Z event=SIGN_IN outcome=SUCCESS reason=- user=17 session=170 client=203.0.113.7 count=1",
        "at=2027-01-01T00:00:01Z event=SIGN_IN outcome=FAILURE reason=INVALID_CREDENTIALS user=17 session=- "
            + "client=v6/64:20010db800010002 count=1",
        "at=2027-01-01T00:00:01Z event=REGISTRATION outcome=FAILURE reason=ERROR user=- session=- client=unknown count=1");
  }

  /** A String parameter would be the way for text of a client to get into a line. */
  @Test
  void nothingAcceptsText() {
    assertThat(Arrays.stream(SecurityLog.class.getDeclaredMethods()).filter(m -> !m.isSynthetic())
        .filter(m -> !Modifier.isPrivate(m.getModifiers())))
        .isNotEmpty()
        .allSatisfy((Method m) -> assertThat(m.getParameterTypes()).as(m.getName())
            .doesNotContain(String.class, CharSequence.class, Object.class));
  }

  /** The event does not need a request, e.g. if a job finds the reuse one day. */
  @Test
  void aReuseOutsideOfARequestIsLoggedToo() {
    log.on(new RefreshTokenReused(17L, clock.instant()));

    assertThat(lines.withoutTime()).containsExactly(
        "event=TOKEN_REUSED outcome=FAILURE reason=ALL_SESSIONS_ENDED user=17 session=- client=unknown count=1");
  }

  /** AuthController finds the reason by the name; a code without one would only be OTHER. */
  @Test
  void everyCodeOfAnAuthExceptionHasAReason() throws Exception {
    var codes = new TreeSet<String>();
    try (var files = Files.walk(Path.of("src/main/java"))) {
      for (Path file : files.filter(f -> f.toString().endsWith(".java")).toList()) {
        Pattern.compile("AuthException\\(\"([A-Z_]+)\"").matcher(Files.readString(file)).results()
            .forEach(match -> codes.add(match.group(1)));
      }
    }
    assertThat(codes).contains("INVALID_CREDENTIALS", "LINK_EXPIRED");
    assertThat(Arrays.stream(Reason.values()).map(Enum::name)).containsAll(codes);
  }

  // ----- counting -----

  @Test
  void countedEventsAreOneLinePerClientAndReason() {
    rejected("203.0.113.7");
    rejected("203.0.113.7");
    rejected("203.0.113.8");
    log.count(Event.ACCESS_TOKEN_REJECTED, Reason.INVALID, from("203.0.113.7"));
    log.count(Event.CSRF_REFUSED, Reason.INVALID, from("203.0.113.7"));
    assertThat(lines.all()).isEmpty();
    clock.advance(Duration.ofMinutes(1));

    log.writeCounts();

    assertThat(lines.all()).allMatch(line -> line.startsWith("at=2027-01-01T00:01:00Z "));
    assertThat(lines.withoutTime()).containsExactlyInAnyOrder(
        rejectedLine("203.0.113.7", 2), rejectedLine("203.0.113.8", 1),
        "event=ACCESS_TOKEN_REJECTED outcome=FAILURE reason=INVALID user=- session=- client=203.0.113.7 count=1",
        "event=CSRF_REFUSED outcome=FAILURE reason=INVALID user=- session=- client=203.0.113.7 count=1");
  }

  @Test
  void theNextMinuteStartsAtZeroAndAQuietOneWritesNothing() {
    rejected("203.0.113.7");
    log.writeCounts();
    lines.clear();

    log.writeCounts();
    assertThat(lines.all()).isEmpty();

    rejected("203.0.113.7");
    log.writeCounts();
    assertThat(lines.withoutTime()).containsExactly(rejectedLine("203.0.113.7", 1));
  }

  private static String address(int i) {
    return "198.51." + i / 200 + "." + (i % 200 + 1);
  }

  /** Nothing gets lost beyond the bound, only the client; one that has its own counter keeps it. */
  @Test
  void beyondTheBoundThereIsOneCommonCounterPerReason() {
    for (int i = 0; i < SecurityLog.MAX_COUNTERS + 30; i++) {
      rejected(address(i));
    }
    rejected(address(0));
    log.count(Event.ACCESS_TOKEN_REJECTED, Reason.INVALID, from(address(0)));

    log.writeCounts();

    assertThat(lines.withoutTime()).hasSize(SecurityLog.MAX_COUNTERS + 2)
        .contains(rejectedLine(address(0), 2), rejectedLine(address(SecurityLog.MAX_COUNTERS - 1), 1),
            rejectedLine("-", 30),
            "event=ACCESS_TOKEN_REJECTED outcome=FAILURE reason=INVALID user=- session=- client=- count=1");
  }

  @Test
  void aFloodOfOneEventDoesNotHideTheClientsOfAnother() {
    for (int i = 0; i < 2 * SecurityLog.MAX_COUNTERS; i++) {
      rejected(address(i));
    }
    log.count(Event.CSRF_REFUSED, Reason.MISSING, from("203.0.113.7"));

    log.writeCounts();

    assertThat(lines.withoutTime()).contains(
        "event=CSRF_REFUSED outcome=FAILURE reason=MISSING user=- session=- client=203.0.113.7 count=1");
  }

  /** The counts are taken again and again while others count: each event is in exactly one line. */
  @Test
  void nothingIsLostOrCountedTwiceWhileTheCountsAreWritten() throws Exception {
    lines.onlyHere();
    int threads = 8;
    int each = 20_000;
    var counting = new AtomicBoolean(true);
    var writer = Thread.ofPlatform().start(() -> {
      while (counting.get()) {
        log.writeCounts();
      }
    });
    try (var pool = Executors.newFixedThreadPool(threads)) {
      for (int t = 0; t < threads; t++) {
        String client = "203.0.113." + (t % 2 + 1); // four threads share each counter
        pool.submit(() -> {
          for (int i = 0; i < each; i++) {
            rejected(client);
          }
        });
      }
    } // waits for all of them
    counting.set(false);
    writer.join();
    log.writeCounts();

    assertThat(lines.all()).hasSizeGreaterThan(2); // it was really written in between
    assertThat(lines.all().stream().mapToLong(line -> Long.parseLong(line.replaceFirst(".* count=", ""))).sum())
        .isEqualTo((long) threads * each);
  }

  // ----- the last minute -----

  /** Asked for once a minute, runs every few milliseconds. */
  private static class FastScheduler extends ThreadPoolTaskScheduler {
    final List<Duration> asked = new CopyOnWriteArrayList<>();

    @Override
    public ScheduledFuture<?> scheduleAtFixedRate(Runnable task, Instant start, Duration period) {
      asked.add(period);
      return super.scheduleAtFixedRate(task, Instant.now(), Duration.ofMillis(10));
    }
  }

  /** With the setting of the application and without any call from here. */
  @Test
  void theCountsAreWrittenEveryMinuteByTheClock() throws Exception {
    var scheduler = new FastScheduler();
    try (var context = new AnnotationConfigApplicationContext()) {
      context.registerBean(Clock.class, () -> clock);
      context.registerBean(TaskScheduler.class, () -> scheduler);
      context.register(SchedulingConfig.class, SecurityLog.class);
      context.refresh();
      context.getBean(SecurityLog.class).count(Event.CSRF_REFUSED, Reason.INVALID, from("203.0.113.7"));

      for (int i = 0; i < 500 && lines.all().isEmpty(); i++) {
        Thread.sleep(10);
      }
      // Before the context is closed, which would write them too.
      assertThat(lines.withoutTime()).containsExactly(
          "event=CSRF_REFUSED outcome=FAILURE reason=INVALID user=- session=- client=203.0.113.7 count=1");
    }
    assertThat(scheduler.asked).containsExactly(Duration.ofMinutes(1));
  }

  /** A slow disk must not stop the requests, which count while the lines are written. */
  @Test
  void countingGoesOnWhileALineIsWritten() throws Exception {
    var writing = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    lines.failFor(_ -> {
      writing.countDown();
      try {
        release.await(20, TimeUnit.SECONDS);
      } catch (InterruptedException _) {
        Thread.currentThread().interrupt();
      }
      return false; // slow, but it works
    });
    rejected("203.0.113.1");
    var writer = Thread.ofPlatform().start(log::writeCounts);
    try {
      assertThat(writing.await(5, TimeUnit.SECONDS)).isTrue();

      var request = Thread.ofPlatform().start(() -> rejected("203.0.113.2"));

      assertThat(request.join(Duration.ofSeconds(5))).as("counted without waiting for the line").isTrue();
      assertThat(lines.all()).isEmpty();
    } finally {
      release.countDown();
      writer.join();
    }
    log.writeCounts();
    assertThat(lines.withoutTime()).containsExactly(rejectedLine("203.0.113.1", 1), rejectedLine("203.0.113.2", 1));
  }

  @Test
  void theLastMinuteIsWrittenAtShutdown() {
    try (var context = new AnnotationConfigApplicationContext()) {
      context.registerBean(Clock.class, () -> clock);
      context.register(SecurityLog.class);
      context.refresh();
      context.getBean(SecurityLog.class)
          .count(Event.CSRF_REFUSED, Reason.INVALID, from("203.0.113.7"));
      assertThat(lines.all()).isEmpty();
    }

    assertThat(lines.withoutTime()).containsExactly(
        "event=CSRF_REFUSED outcome=FAILURE reason=INVALID user=- session=- client=203.0.113.7 count=1");
  }

  // ----- a log that fails -----

  @Test
  @ExtendWith(OutputCaptureExtension.class)
  void aFailureIsReportedInTheOrdinaryLogAndNeverThrown(CapturedOutput output) {
    lines.failFor(_ -> true);

    assertThatCode(() -> {
      log.success(Event.SIGN_IN, 17L, 170L, from("203.0.113.7"));
      log.failure(Event.SIGN_IN, Reason.BUSY, null, null, from("203.0.113.7"));
      log.on(new RefreshTokenReused(17L, clock.instant()));
      rejected("203.0.113.7");
      log.writeCounts();
    }).doesNotThrowAnyException();

    assertThat(output.getAll()).contains("A security event was not logged (IllegalStateException");
  }

  @Test
  void aLineThatFailsTakesNoOtherOneWithItAndNothingComesTwice() {
    rejected("203.0.113.1");
    rejected("203.0.113.2");
    rejected("203.0.113.3");
    lines.failFor(line -> line.contains("client=203.0.113.2 "));

    log.writeCounts();
    lines.failFor(_ -> false);
    log.writeCounts();

    assertThat(lines.withoutTime()).containsExactlyInAnyOrder(rejectedLine("203.0.113.1", 1),
        rejectedLine("203.0.113.3", 1));
  }
}
