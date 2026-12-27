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
import java.util.ArrayList;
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
            // Another reason has places of its own.
            "event=ACCESS_TOKEN_REJECTED outcome=FAILURE reason=INVALID user=- session=- client=" + address(0)
                + " count=1");
  }

  /** The i-th client (/64) of one /48. */
  private static String inOneNetwork(int i) {
    return "2001:db8:1:" + Integer.toHexString(i) + "::1";
  }

  private static String clientInOneNetwork(int i) {
    return "v6/64:20010db80001%04x".formatted(i);
  }

  private void over(long user, long session, String address) {
    log.count(Event.ACCESS_TOKEN_REJECTED, Reason.SESSION_OVER, user, session, from(address));
  }

  private static String overLine(Object user, Object session, String client, long count) {
    return "event=ACCESS_TOKEN_REJECTED outcome=FAILURE reason=SESSION_OVER user=" + user + " session=" + session
        + " client=" + client + " count=" + count;
  }

  private long sumOfCounts() {
    return lines.all().stream().mapToLong(line -> Long.parseLong(line.replaceFirst(".* count=", ""))).sum();
  }

  @Test
  void oneNetworkTakesOnlyItsShareAndTheRestIsCountedForItAsAWhole() {
    int clients = 3 * SecurityLog.MAX_COUNTERS;
    for (int i = 0; i < clients; i++) {
      rejected(inOneNetwork(i));
    }
    rejected(inOneNetwork(0));
    rejected("2001:db8:2::1");
    rejected("203.0.113.7");

    log.writeCounts();

    assertThat(lines.withoutTime()).hasSize(SecurityLog.MAX_SHARE + 3)
        .contains(rejectedLine(clientInOneNetwork(0), 2),
            rejectedLine(clientInOneNetwork(SecurityLog.MAX_SHARE - 1), 1),
            rejectedLine("v6/48:20010db80001", clients - SecurityLog.MAX_SHARE),
            rejectedLine("v6/64:20010db800020000", 1), rejectedLine("203.0.113.7", 1));
  }

  @Test
  void oneUserTakesOnlyItsShareAndTheRestIsCountedForTheUserAsAWhole() {
    int sessions = 3 * SecurityLog.MAX_COUNTERS;
    for (int i = 0; i < sessions; i++) {
      over(7, i, address(i));
    }
    over(7, 0, address(0));
    over(9, 90, "203.0.113.7");

    log.writeCounts();

    assertThat(lines.withoutTime()).hasSize(SecurityLog.MAX_SHARE + 2)
        .contains(overLine(7, 0, address(0), 2),
            overLine(7, "-", "-", sessions - SecurityLog.MAX_SHARE),
            overLine(9, 90, "203.0.113.7", 1));
  }

  /** The network has its share here too, but the user is known, which says more than the network. */
  @Test
  void manyUsersOfOneNetworkKeepTheirIds() {
    for (int user = 0; user < SecurityLog.MAX_SHARE + 2; user++) {
      over(user, 10 * user, inOneNetwork(user));
      over(user, 10 * user + 1, inOneNetwork(user));
    }

    log.writeCounts();

    assertThat(lines.withoutTime()).contains(overLine(0, 0, clientInOneNetwork(0), 1),
        overLine(SecurityLog.MAX_SHARE, "-", "-", 2), overLine(SecurityLog.MAX_SHARE + 1, "-", "-", 2));
    assertThat(sumOfCounts()).isEqualTo(2L * (SecurityLog.MAX_SHARE + 2));
  }

  /** Several accounts are tried at once: each one can still be found by its id. The numbers are fixed on purpose. */
  @Test
  void nineAccountsTriedFromSixAddressesEachKeepTheirIds() {
    var expected = new ArrayList<String>();
    for (long user = 1; user <= 9; user++) {
      String line = "event=SIGN_IN outcome=FAILURE reason=INVALID_CREDENTIALS user=" + user + " session=- client=";
      for (int i = 0; i < 6; i++) {
        String client = address((int) user * 10 + i);
        log.count(Event.SIGN_IN, Reason.INVALID_CREDENTIALS, user, null, from(client));
        log.count(Event.SIGN_IN, Reason.INVALID_CREDENTIALS, user, null, from(client));
        expected.add(line + (i < 5 ? client : "-") + " count=2");
      }
    }

    log.writeCounts();

    assertThat(expected).hasSize(54);
    assertThat(lines.withoutTime()).containsExactlyInAnyOrderElementsOf(expected);
  }

  /** It has its place already, so its events are not mixed with those of others. */
  @Test
  void theLineOfAUserOrANetworkGoesOnCountingWhenAllPlacesAreUsedUp() {
    for (int i = 0; i <= SecurityLog.MAX_SHARE; i++) { // the last one starts the line of the whole
      over(7, i, address(i));
      rejected(inOneNetwork(i));
    }
    for (int i = 0; i < SecurityLog.MAX_COUNTERS; i++) { // more than there are places left
      over(100 + i, i, address(i));
      rejected(address(i));
    }

    over(7, 70, "203.0.113.7");
    rejected(inOneNetwork(70));
    log.writeCounts();

    int withoutPlace = SecurityLog.MAX_SHARE + 1;
    assertThat(lines.withoutTime()).hasSize(2 * (SecurityLog.MAX_COUNTERS + 1))
        .contains(overLine(7, "-", "-", 2), overLine("-", "-", "-", withoutPlace),
            rejectedLine("v6/48:20010db80001", 2), rejectedLine("-", withoutPlace));
  }

  @Test
  void eventsWithoutAUserDoNotTakeThePlacesOfUsers() {
    for (int i = 0; i < 2 * SecurityLog.MAX_COUNTERS; i++) {
      log.count(Event.TOKEN_REFRESH, Reason.INVALID_REFRESH_TOKEN, from(address(i)));
    }
    log.count(Event.TOKEN_REFRESH, Reason.INVALID_REFRESH_TOKEN, 7L, 70L, from("203.0.113.7"));

    log.writeCounts();

    assertThat(lines.withoutTime()).contains("event=TOKEN_REFRESH outcome=FAILURE reason=INVALID_REFRESH_TOKEN "
        + "user=7 session=70 client=203.0.113.7 count=1");
  }

  /** Everything at once, many networks and users too: bounded, and the sum is the number of events. */
  @Test
  void theNumberOfLinesIsBoundedAndNoCountIsDropped() {
    int events = 0;
    for (int i = 0; i < 2_000; i++) {
      rejected("2001:db8:%x:%x::1".formatted(i / 20, i));
      rejected(address(i));
      over(i / 20, i, "2001:db8:%x:%x::1".formatted(i / 100, i));
      over(i, i, address(i));
      events += 4;
    }

    log.writeCounts();

    assertThat(lines.withoutTime()).doesNotHaveDuplicates().hasSize(2 * (SecurityLog.MAX_COUNTERS + 1));
    assertThat(sumOfCounts()).isEqualTo(events);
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
        int kind = t % 4; // two threads share the counters of each kind
        pool.submit(() -> {
          for (int i = 0; i < each; i++) {
            switch (kind) {
              case 0 -> rejected("203.0.113.1");
              case 1 -> rejected(address(i % 200)); // more than there are places
              case 2 -> rejected(inOneNetwork(i % 20)); // more than its share
              default -> over(7, i % 20, "203.0.113.1");
            }
          }
        });
      }
    } // waits for all of them
    counting.set(false);
    writer.join();
    log.writeCounts();

    // It was really written in between: once alone cannot give more lines than this.
    assertThat(lines.all()).hasSizeGreaterThan(2 * (SecurityLog.MAX_COUNTERS + 1));
    assertThat(sumOfCounts()).isEqualTo((long) threads * each);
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
