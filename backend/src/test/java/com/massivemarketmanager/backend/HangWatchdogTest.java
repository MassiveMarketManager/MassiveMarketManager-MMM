package com.massivemarketmanager.backend;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import jdk.management.VirtualThreadSchedulerMXBean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.extension.TestExecutionExceptionHandler;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.SpringApplication;

class HangWatchdogTest {

  private static final int NEVER = Integer.MAX_VALUE;
  private static final int NORMAL = 2;
  private static final int RAISED = 4;

  private static final HangWatchdog.SignOfLife VIRTUAL_THREAD = Thread::startVirtualThread;
  private static final HangWatchdog.SignOfLife NONE = _ -> { };

  private final ByteArrayOutputStream out = new ByteArrayOutputStream();
  private final CountDownLatch ended = new CountDownLatch(1);

  /** What the watchdog did, in this order: "question", "trial" or the new number of carrier threads. */
  private final Queue<String> actions = new ConcurrentLinkedQueue<>();
  private final Queue<Thread> trialThreads = new ConcurrentLinkedQueue<>();

  private final FakeCarriers carriers = new FakeCarriers();

  private int answeredUntilRemoved = 2;
  /** Two hangs begin at least 3 checks apart (one answered, two missed), so three never fit into 5. */
  private int checksForThreeHangs = 5;
  private long trialPauseMillis = 1;

  /** Replaces the sign of life of every test at its end: the watchdog then ends, and with it its threads. */
  private volatile boolean dead;

  private HangWatchdog watchdog;
  private Process process;

  @TempDir
  private Path directory;

  /** A rare failure may never come back, so its message has to say everything. Runs before endEverything. */
  @RegisterExtension
  final TestExecutionExceptionHandler failures = (_, failure) -> {
    throw process == null ? failure : new AssertionError(failure + diagnosis(), failure);
  };

  private class FakeCarriers implements HangWatchdog.Carriers {
    private volatile int number = NORMAL;

    @Override
    public int get() {
      return number;
    }

    @Override
    public void set(int number) {
      this.number = number;
      actions.add(String.valueOf(number));
    }
  }

  private void start(int missedUntilAdded, int missedUntilEnd, long lineMillis, HangWatchdog.SignOfLife signOfLife,
      OutputStream output) {
    start(missedUntilAdded, missedUntilEnd, lineMillis, signOfLife, carriers, output);
  }

  private void start(int missedUntilAdded, int missedUntilEnd, long lineMillis, HangWatchdog.SignOfLife signOfLife,
      HangWatchdog.Carriers carriers, OutputStream output) {
    var settings = new HangWatchdog.Settings(2, missedUntilAdded, missedUntilEnd, answeredUntilRemoved,
        checksForThreeHangs, RAISED, trialPauseMillis, lineMillis, 0);
    watchdog = new HangWatchdog(settings, answer -> {
      actions.add(isTrial() ? "trial" : "question");
      if (isTrial()) {
        trialThreads.add(Thread.currentThread());
      }
      if (!dead) {
        signOfLife.ask(answer);
      }
    }, carriers, output, ended::countDown);
    watchdog.startThreads();
  }

  private static boolean isTrial() {
    return Thread.currentThread().getName().equals("hang-watchdog-trial");
  }

  private long count(String action) {
    return actions.stream().filter(action::equals).count();
  }

  private List<String> changesOfTheCarriers() {
    return actions.stream().filter(a -> a.matches("\\d")).toList();
  }

  private String written() {
    return out.toString(StandardCharsets.UTF_8);
  }

  @AfterEach
  void endEverything() throws InterruptedException {
    dead = true;
    if (process != null) {
      process.destroyForcibly().waitFor(10, TimeUnit.SECONDS); // it keeps files in the directory open
    }
    if (watchdog != null) {
      assertThat(ended.await(10, TimeUnit.SECONDS)).as("ended").isTrue();
    }
  }

  /** What the ticket (#318) and its owner ask for. */
  @Test
  void hasTheAgreedTimesInProduction() {
    var settings = HangWatchdog.PRODUCTION;

    assertThat(settings.missedUntilAdded() * settings.intervalMillis()).as("carriers added").isEqualTo(10_000);
    assertThat(settings.missedUntilEnd() * settings.intervalMillis()).as("end").isEqualTo(30_000);
    assertThat(settings.checksForThreeHangs() * settings.intervalMillis()).as("three hangs").isEqualTo(5 * 60_000);
    assertThat(settings.carriers()).isEqualTo(64);
    assertThat(settings.lineMillis()).isBetween(100L, 2_000L);
    assertThat(settings.answeredUntilRemoved()).isGreaterThan(1);
    assertThat(2 * settings.rehearsalMillis()).as("both rehearsals").isBetween(1_000L, 10_000L);
  }

  @Test
  void staysSilentWhileVirtualThreadsRun() {
    start(200, 300, 1000, VIRTUAL_THREAD, out);

    eventually(() -> count("question") > 100);

    assertThat(actions).containsOnly("question");
    assertThat(ended.getCount()).isOne();
    assertThat(out.size()).isZero();
  }

  /** Whatever is started during a hang stays there, so its number is limited. */
  @Test
  void addsCarriersOnceAndEndsTheProcessWithoutASignOfLife() throws Exception {
    start(2, 200, 1000, NONE, out);

    assertThat(ended.await(10, TimeUnit.SECONDS)).isTrue();
    assertThat(watchdog.join(10_000)).isTrue();

    assertThat(actions).startsWith("question", "4", "trial").hasSize(2 + 2 * RAISED);
    assertThat(count("trial")).isEqualTo(2 * RAISED);
    assertThat(trialThreads).as("each from a platform thread of its own").doesNotHaveDuplicates()
        .noneMatch(Thread::isVirtual);
    assertThat(written()).isEqualTo(text(HangWatchdog.ADDED) + text(HangWatchdog.NOT_CURED));
  }

  /** Every time the carriers are removed, the next hang begins. */
  private void answerOnlyWithMoreCarriers(Runnable answer) {
    if (carriers.get() == RAISED) {
      answer.run();
    }
  }

  @Test
  void removesTheCarriersAfterTwoAnswersAndHelpsAgainInTheNextHang() {
    start(2, 200, 1000, this::answerOnlyWithMoreCarriers, out);

    eventually(() -> count("2") >= 2);

    var seen = List.copyOf(actions);
    assertThat(changesOfTheCarriers()).startsWith("4", "2", "4", "2");
    // The first good check is the answer to a trial, the second one to this question.
    assertThat(seen.subList(seen.indexOf("4"), seen.indexOf("2"))).contains("question");
    assertThat(ended.getCount()).isOne();
    String both = text(HangWatchdog.ADDED) + text(HangWatchdog.REMOVED);
    // AGAIN: on a busy computer a hang can begin while the carriers are still there.
    eventually(() -> written().replace(text(HangWatchdog.AGAIN), "").startsWith(both + both));
  }

  /** The next question comes during the pause after the first trial task, which has already answered. */
  @Test
  void sendsNoFurtherTrialAfterTheFirstAnswer() {
    trialPauseMillis = 100; // many checks, but fewer than until the next hang
    start(150, 300, 1000, this::answerOnlyWithMoreCarriers, out);

    eventually(() -> count("question") >= 2);

    assertThat(actions).startsWith("question", "4", "trial", "question");
  }

  @Test
  void aLateTrialDoesNotAnswerTheNextQuestion() {
    var late = new AtomicReference<Runnable>();
    start(2, 200, 1000, answer -> {
      if (isTrial()) {
        if (!late.compareAndSet(null, answer)) {
          answer.run();
        }
      } else if (late.get() != null) {
        late.get().run(); // the first trial, for an earlier question
      }
    }, out);

    eventually(() -> written().contains(text(HangWatchdog.AGAIN)));

    assertThat(changesOfTheCarriers()).containsExactly("4");
  }

  @Test
  void endsTheProcessAtTheThirdHangInAShortTime() throws Exception {
    checksForThreeHangs = 10_000;
    start(2, 200, 1000, this::answerOnlyWithMoreCarriers, out);

    assertThat(ended.await(10, TimeUnit.SECONDS)).isTrue();

    assertThat(written()).startsWith(text(HangWatchdog.ADDED)).endsWith(text(HangWatchdog.THIRD_HANG));
    assertThat(written().lines().filter(l -> (l + "\n").equals(text(HangWatchdog.ADDED))
        || (l + "\n").equals(text(HangWatchdog.AGAIN)))).as("hangs before the third").hasSize(2);
  }

  /** Only trials are answered: the next hang begins long before the carriers would be removed. */
  @Test
  void aHangWithAddedCarriersCountsAndIsHandledToo() throws Exception {
    answeredUntilRemoved = 1_000;
    checksForThreeHangs = 10_000;
    start(2, 200, 1000, answer -> {
      if (isTrial()) {
        answer.run();
      }
    }, out);

    assertThat(ended.await(10, TimeUnit.SECONDS)).isTrue();

    assertThat(changesOfTheCarriers()).containsExactly("4");
    assertThat(written()).isEqualTo(
        text(HangWatchdog.ADDED) + text(HangWatchdog.AGAIN) + text(HangWatchdog.THIRD_HANG));
  }

  /** The counter alone counts the hangs: here every answer is late, and nobody can add carriers. */
  @Test
  void endsTheProcessAtTheThirdHangAlsoWithoutTheBean() throws Exception {
    checksForThreeHangs = 10_000;
    start(2, 1_000, 1000, answer -> Thread.startVirtualThread(() -> {
      pause(50);
      answer.run();
    }), null, out);

    assertThat(ended.await(10, TimeUnit.SECONDS)).isTrue();

    assertThat(written()).isEqualTo(text(HangWatchdog.THIRD_HANG));
  }

  /** 60 checks of 5 seconds are 5 minutes, 12 are one. */
  @Test
  void countsThreeHangsInASlidingWindow() {
    var inside = new HangWatchdog.Hangs(60);
    assertThat(inside.begins(3)).isFalse();
    assertThat(inside.begins(30)).isFalse();
    assertThat(inside.begins(63)).isTrue();

    var outside = new HangWatchdog.Hangs(60);
    assertThat(outside.begins(3)).isFalse();
    assertThat(outside.begins(3 + 4 * 12)).isFalse();
    assertThat(outside.begins(3 + 61)).isFalse();
    // The next one is compared with the second, not with the first.
    assertThat(outside.begins(3 + 4 * 12 + 60)).isTrue();
  }

  /** The helper asks again on its own when no thread can be started. The last good check was long ago then. */
  @Test
  void keepsTheCarriersDuringAHangInWhichNoThreadCanBeStarted() throws Exception {
    start(2, 200, 1000, answer -> {
      if (count("2") > 0) {
        throw new OutOfMemoryError("unable to create native thread");
      }
      answerOnlyWithMoreCarriers(answer);
    }, out);

    assertThat(ended.await(10, TimeUnit.SECONDS)).isTrue();

    assertThat(changesOfTheCarriers()).containsExactly("4", "2", "4");
  }

  /** Every answer is late by several checks, all together by far more than the watchdog accepts in a row. */
  @Test
  void startsToCountAgainAfterALateAnswer() {
    start(200, 200, 1000, answer -> Thread.startVirtualThread(() -> {
      pause(30);
      answer.run();
    }), out);

    eventually(() -> count("question") > 30);

    assertThat(actions).containsOnly("question");
    assertThat(ended.getCount()).isOne();
  }

  @Test
  void doesNotLowerAHigherNumberOfCarriers() throws Exception {
    carriers.number = RAISED + 1;
    start(2, 200, 1000, NONE, out);

    assertThat(ended.await(10, TimeUnit.SECONDS)).isTrue();

    assertThat(actions).containsOnly("question", "trial");
  }

  /** The first line is already stuck, so nothing after it may wait for the writer. */
  @Test
  void worksAlsoIfNoLineCanBeWritten() throws Exception {
    var release = new CountDownLatch(1);
    start(2, 200, 100, answer -> {
      if (carriers.get() == RAISED && count("2") == 0) {
        answer.run();
      }
    }, new OutputStream() {
      @Override
      public void write(int b) throws IOException {
        try {
          release.await();
        } catch (InterruptedException e) {
          throw new IOException(e);
        }
      }
    });

    assertThat(ended.await(10, TimeUnit.SECONDS)).isTrue();
    assertThat(changesOfTheCarriers()).startsWith("4", "2");
    release.countDown();
  }

  @Test
  void endsTheProcessAlsoIfWritingTheLineFails() throws Exception {
    start(2, 6, 60_000, NONE, new OutputStream() {
      @Override
      public void write(int b) throws IOException {
        throw new IOException("closed");
      }
    });

    assertThat(ended.await(10, TimeUnit.SECONDS)).isTrue();
  }

  /** The interrupt stands for any error while the counter waits for the last line. */
  @Test
  void endsTheProcessAlsoAfterAnErrorInTheLastStep() throws Exception {
    var lastLine = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    start(2, 6, 60_000, NONE, new OutputStream() {
      @Override
      public void write(int b) {
      }

      @Override
      public void write(byte[] bytes, int offset, int length) {
        if (bytes == HangWatchdog.NOT_CURED) {
          lastLine.countDown();
          Hanging.await(release);
        }
      }
    });
    assertThat(lastLine.await(10, TimeUnit.SECONDS)).isTrue();

    Thread.getAllStackTraces().keySet().stream().filter(t -> t.getName().equals("hang-watchdog"))
        .forEach(Thread::interrupt);

    assertThat(ended.await(10, TimeUnit.SECONDS)).isTrue();
    release.countDown();
    assertThat(watchdog.join(10_000)).as("all threads ended").isTrue();
  }

  /** Also a thread that is stuck while it starts a virtual thread is a hang. */
  @Test
  void endsTheProcessIfAskingBlocks() throws Exception {
    var release = new CountDownLatch(1);
    start(2, 6, 100, _ -> {
      try {
        release.await();
      } catch (InterruptedException _) {
        Thread.currentThread().interrupt();
      }
    }, out);

    assertThat(ended.await(10, TimeUnit.SECONDS)).isTrue();
    release.countDown();
  }

  @Test
  void endsTheProcessIfTheCarriersCannotBeChanged() throws Exception {
    start(2, 200, 1000, NONE, new HangWatchdog.Carriers() {
      @Override
      public int get() {
        return NORMAL;
      }

      @Override
      public void set(int number) {
        throw new UnsupportedOperationException("no bean");
      }
    }, out);

    assertThat(ended.await(10, TimeUnit.SECONDS)).isTrue();
    assertThat(written()).contains("java.lang.UnsupportedOperationException: no bean\n")
        .doesNotContain(text(HangWatchdog.ADDED)).endsWith(text(HangWatchdog.NOT_CURED));
  }

  @Test
  void endsTheProcessWithoutTheBean() throws Exception {
    start(2, 6, 1000, NONE, null, out);

    assertThat(ended.await(10, TimeUnit.SECONDS)).isTrue();
    assertThat(written()).isEqualTo(text(HangWatchdog.NOT_CURED));
  }

  @Test
  void anErrorOfItsOwnIsReportedAndIsNoHang() {
    start(200, 300, 1000, _ -> {
      throw new IllegalStateException("broken");
    }, out);

    eventually(() -> count("question") > 300); // more than the checks until the end

    assertThat(actions).containsOnly("question");
    assertThat(ended.getCount()).isOne();
    eventually(() -> written().contains("it goes on: java.lang.IllegalStateException: broken\n"));
  }

  /** The application cannot start virtual threads then, either. */
  @Test
  void endsTheProcessIfNoThreadCanBeStarted() throws Exception {
    start(NEVER, 200, 1000, _ -> {
      throw new OutOfMemoryError("unable to create native thread");
    }, out);

    assertThat(ended.await(10, TimeUnit.SECONDS)).isTrue();
    assertThat(count("question")).as("asks again").isGreaterThan(1);
  }

  /** A rehearsal that takes too long must not go on next to the real watchdog. */
  @Test
  void canBeStoppedWithoutEndingTheProcess() throws Exception {
    start(2, 200, 1000, this::answerOnlyWithMoreCarriers, out);
    eventually(() -> count("4") >= 2);

    watchdog.stop();

    assertThat(watchdog.join(10_000)).as("all threads ended").isTrue();
    assertThat(ended.getCount()).isOne();
    watchdog = null;
  }

  /**
   * Stuck: the helper and a trial of the rehearsal go on in the middle of a real hang, right after the real
   * watchdog has added carriers, and must not take them away. 12 trials without an answer: all three attempts are
   * incomplete. 8: the third one would be complete, but two take at least 1200 ms, more than all have together.
   */
  @ParameterizedTest
  @CsvSource({"true, 0, 1000", "false, 12, 5000", "false, 8, 1000"})
  void curesAHangAlsoWithoutACompleteRehearsal(boolean rehearsalGetsStuck, int trialsWithoutAnswer,
      int rehearsalMillis) throws Exception {
    process = curableJava(1, false, rehearsalGetsStuck, trialsWithoutAnswer, rehearsalMillis);

    waitForTheEnd();

    assertThat(process.exitValue()).as("0: everything went on, with the normal number of carriers").isZero();
    assertThat(errorOutput().replace(text(HangWatchdog.AGAIN), "")).isEqualTo(
        text(HangWatchdog.NOT_REHEARSED) + text(HangWatchdog.ADDED) + text(HangWatchdog.REMOVED));
  }

  /**
   * The hang of #318 in a JVM of its own. Loading a class could wait for one of the stuck threads, so none may
   * be loaded until it is over. 4 trials without an answer: the first attempt of the rehearsal is incomplete.
   */
  @ParameterizedTest
  @CsvSource({"1, false, 0", "2, false, 0", "1, true, 0", "1, false, 4"})
  void curesARealHang(int hangs, boolean outputsAreBlocked, int trialsWithoutAnswer) throws Exception {
    process = curableJava(hangs, outputsAreBlocked, false, trialsWithoutAnswer, 5_000);

    waitForTheEnd();

    assertThat(process.exitValue()).as("0: everything went on, with the normal number of carriers").isZero();
    if (!outputsAreBlocked) {
      // AGAIN: on a busy computer a hang can begin while the carriers are still there.
      assertThat(errorOutput().replace(text(HangWatchdog.AGAIN), ""))
          .isEqualTo((text(HangWatchdog.ADDED) + text(HangWatchdog.REMOVED)).repeat(hangs));
    }
    var loaded = loadedClasses();
    int hang = indexOf(loaded, Hanging.Started.class);
    int cured = indexOf(loaded, Hanging.Cured.class);
    assertThat(hang).as("the hang").isNotNegative().isLessThan(cured);
    assertThat(loaded.subList(hang + 1, cured)).as("loaded during the hang").isEmpty();
  }

  /** More threads are stuck than there can be carriers, and the owner of the lock never goes on. */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void endsTheProcessIfMoreCarriersDoNotHelp(boolean outputsAreBlocked) throws Exception {
    process = hangingJava(6, 0, 0, 100, outputsAreBlocked, false);

    endsDuringTheHang(HangWatchdog.NOT_CURED, outputsAreBlocked);
  }

  /** With more carriers the others go on, but the hang comes back every time they are removed. */
  @ParameterizedTest
  @CsvSource({"3, false", "40, false", "3, true"})
  void endsTheProcessIfAFewThreadsAreStuckForGood(int stuck, boolean outputsAreBlocked) throws Exception {
    process = hangingJava(50, 60, 0, stuck, outputsAreBlocked, false);

    endsDuringTheHang(HangWatchdog.THIRD_HANG, outputsAreBlocked);
  }

  private void endsDuringTheHang(byte[] lastLine, boolean outputsAreBlocked) throws Exception {
    waitForTheEnd();

    assertThat(process.exitValue()).isEqualTo(HangWatchdog.EXIT_CODE).isNotZero();
    if (!outputsAreBlocked) {
      assertThat(errorOutput()).startsWith(text(HangWatchdog.ADDED)).endsWith(text(lastLine));
    }
    var loaded = loadedClasses();
    int hang = indexOf(loaded, Hanging.Started.class);
    assertThat(hang).as("the hang").isNotNegative();
    assertThat(loaded.subList(hang + 1, loaded.size())).as("loaded during the hang").isEmpty();
  }

  /** A setting that does not exist ends the start early: no database is needed. */
  @Test
  void theWebApplicationStartsOneWatchdogFirst() throws Exception {
    process = java(false, StartedTwice.class.getName(), "--spring.config.location=classpath:/none/none.properties");

    waitForTheEnd();

    assertThat(process.exitValue()).as("threads of the first watchdog, and no others").isEqualTo(3);
    var loaded = loadedClasses();
    assertThat(indexOf(loaded, HangWatchdog.class)).isNotNegative()
        .isLessThan(indexOf(loaded, SpringApplication.class));
    assertThat(loaded).filteredOn(l -> l.contains(" " + HangWatchdog.class.getName() + " source: "))
        .as("the DevTools did call main again").hasSize(2);
  }

  @Test
  void aCommandStartsNoWatchdog() throws Exception {
    process = java(false, BackendApplication.class.getName(), "misspelled");

    waitForTheEnd();

    assertThat(process.exitValue()).isEqualTo(2);
    assertThat(indexOf(loadedClasses(), BackendApplication.class)).isNotNegative();
    assertThat(indexOf(loadedClasses(), HangWatchdog.class)).isNegative();
  }

  @Test
  void aFailureSaysHowTheProcessEnded() throws Exception {
    process = hangingJava(6, 0, 0, 100, false, false);
    waitForTheEnd();
    var failure = new AssertionError("the original one");

    assertThatThrownBy(() -> failures.handleTestExecutionException(null, failure)).hasCauseReference(failure)
        .hasMessageStartingWith(failure.toString())
        .hasMessageContainingAll("ended with exit code " + process.exitValue(), "Hanging 6 0 0 100 false false",
            text(HangWatchdog.ADDED).strip(), Hanging.Started.class.getName() + " source: ")
        .hasMessageNotContaining("not available");
  }

  @Test
  void aFailureSaysWhereTheProcessIsStuck() throws Exception {
    process = hangingJava(600, 0, 0, 100, true, false);
    for (int i = 0; i < 200 && indexOf(loadedClasses(), Hanging.Started.class) < 0; i++) {
      pause(100);
    }
    var failure = new AssertionError("the original one");

    assertThatThrownBy(() -> failures.handleTestExecutionException(null, failure)).hasCauseReference(failure)
        .hasMessageContainingAll("still running", "a pipe that nobody reads", "\"hang-watchdog-helper\"")
        .hasMessageNotContaining("not available");
  }

  /**
   * Main class of a JVM that is started twice: inside the first call, the DevTools call this method again, in
   * another thread and with our classes loaded again. The second call ends the JVM.
   */
  static class StartedTwice {

    public static void main(String[] args) throws InterruptedException {
      var before = watchdogThreads();
      try {
        BackendApplication.main(args);
      } catch (RuntimeException _) {
        // the setting that does not exist
      }
      boolean restarted = Thread.currentThread().getName().equals("restartedMain")
          && StartedTwice.class.getClassLoader() != ClassLoader.getSystemClassLoader();
      System.exit(restarted && watchdogThreads().equals(before) ? before.size() : 100);
    }

    private static Set<Thread> watchdogThreads() {
      return Thread.getAllStackTraces().keySet().stream().filter(t -> t.getName().startsWith("hang-watchdog"))
          .collect(Collectors.toSet());
    }
  }

  /** Main class of a JVM with two carrier threads, whose virtual threads hang as in #318. */
  static class Hanging {

    /**
     * Not fewer, and started by the thread of the watchdog that also asks: only then does the scheduler not
     * recover if all trial tasks come from that thread instead of new ones.
     */
    private static final int STUCK = 50;
    private static final int WAITING_BEHIND = 100;

    private static final Object LOCK = new Object();
    private static final AtomicInteger loading = new AtomicInteger();
    private static final AtomicReference<Runnable> beforeTheNextQuestion = new AtomicReference<>();
    private static volatile boolean rehearsalGetsStuck;
    private static final AtomicInteger trialsWithoutAnswer = new AtomicInteger();
    private static final AtomicInteger createdByTheHelper = new AtomicInteger();

    /** Its method runs in the thread that creates another one: here the helper, which creates those of the trials. */
    private static final InheritableThreadLocal<Boolean> SLOW_HELPER = new InheritableThreadLocal<>() {
      @Override
      protected Boolean childValue(Boolean parentValue) {
        if (Thread.currentThread().getName().equals("hang-watchdog-helper")) {
          if (createdByTheHelper.incrementAndGet() > 1) { // the first trial gets stuck itself
            getStuckInTheRehearsal("hang-watchdog-helper");
          }
          if (trialsWithoutAnswer.get() > 0) {
            pause(150);
          }
        }
        return parentValue;
      }
    };

    /** Loaded when the hang begins. */
    static class Started {
    }

    /** Loaded when it is over: the owner of the lock goes on. */
    static class Cured {
    }

    /** The JVM calls it from native code: a virtual thread that waits here keeps its carrier. */
    private static class Loader extends ClassLoader {
      @Override
      public Class<?> loadClass(String name) throws ClassNotFoundException {
        loading.incrementAndGet();
        synchronized (LOCK) {
          return super.loadClass(name);
        }
      }
    }

    /** If the rehearsal changed the real number, it would happen at the worst moment: during a real hang. */
    private static class LateCarriers implements HangWatchdog.Carriers {

      private final HangWatchdog.Carriers real = new HangWatchdog.Scheduler();

      @Override
      public int get() {
        return real.get();
      }

      @Override
      public void set(int number) {
        getStuckInTheRehearsal("hang-watchdog-helper");
        real.set(number);
      }
    }

    /** Goes on when the real watchdog has added carriers. */
    private static void getStuckInTheRehearsal(String thread) {
      if (rehearsalGetsStuck && Thread.currentThread().getName().equals(thread)) {
        var scheduler = ManagementFactory.getPlatformMXBean(VirtualThreadSchedulerMXBean.class);
        while (scheduler.getParallelism() < 64) {
          pause(1);
        }
      }
    }

    /** @param args see {@link #hangingJava} */
    public static void main(String[] args) throws InterruptedException {
      int hangs = Integer.parseInt(args[2]);
      int stuckForGood = Integer.parseInt(args[3]);
      var scheduler = ManagementFactory.getPlatformMXBean(VirtualThreadSchedulerMXBean.class);
      int normal = scheduler.getParallelism();
      // Only one thread is stuck: no hang, but it loads the classes used here.
      hang(1, Runnable::run, () -> { }, () -> { }, true);
      rehearsalGetsStuck = Boolean.parseBoolean(args[5]);
      trialsWithoutAnswer.set(Integer.parseInt(args[6]));
      if (rehearsalGetsStuck || trialsWithoutAnswer.get() > 0) {
        SLOW_HELPER.set(true);
      }
      HangWatchdog.start(new HangWatchdog.Settings(Integer.parseInt(args[8]), 2, Integer.parseInt(args[0]), 2,
          Integer.parseInt(args[1]), 64, 5, 300, Integer.parseInt(args[7])), Hanging::ask, LateCarriers::new);
      rehearsalGetsStuck = false;
      trialsWithoutAnswer.set(0);
      if (normal != 2 || scheduler.getParallelism() != normal) {
        Runtime.getRuntime().halt(1);
      }
      if (Boolean.parseBoolean(args[4])) {
        blockTheOutputs();
      }

      if (stuckForGood > 0) {
        hang(stuckForGood, beforeTheNextQuestion::set, () -> new Started(), () -> { }, false);
      }
      for (int i = 0; i < hangs; i++) {
        hang(STUCK, beforeTheNextQuestion::set, () -> new Started(), () -> new Cured(), true);
        while (scheduler.getParallelism() != normal) {
          Thread.sleep(10);
        }
      }
      Thread.sleep(500); // for the last line
    }

    private static void ask(Runnable answer) {
      getStuckInTheRehearsal("hang-watchdog-trial");
      if (isTrial() && trialsWithoutAnswer.getAndDecrement() > 0) {
        return;
      }
      if (Thread.currentThread().getName().equals("hang-watchdog-helper")) {
        Runnable first = beforeTheNextQuestion.getAndSet(null);
        if (first != null) {
          first.run();
        }
      }
      Thread.startVirtualThread(answer);
    }

    /** Returns when all virtual threads have ended. */
    private static void hang(int stuck, Consumer<Runnable> starter, Runnable started, Runnable cured, boolean ends)
        throws InterruptedException {
      var held = new CountDownLatch(1);
      var release = new CountDownLatch(1);
      var releaser = Thread.ofPlatform().daemon().unstarted(release::countDown);
      Thread.startVirtualThread(() -> {
        synchronized (LOCK) {
          held.countDown();
          await(release); // gives its carrier back, but keeps the lock
          cured.run();
        }
      });
      held.await();

      loading.set(0);
      var done = new CountDownLatch(stuck + WAITING_BEHIND);
      starter.accept(() -> {
        for (int i = 0; i < stuck; i++) {
          Thread.startVirtualThread(() -> {
            try {
              Class.forName("no.such.Type", false, new Loader());
            } catch (ClassNotFoundException _) {
              done.countDown();
            }
          });
        }
      });
      while (loading.get() < Math.min(stuck, 2)) {
        Thread.sleep(1);
      }
      for (int i = 0; i < WAITING_BEHIND; i++) {
        Thread.startVirtualThread(done::countDown);
      }
      started.run();
      if (ends) {
        releaser.start();
      }
      done.await();
    }

    /** Holds the locks of System.out and System.err, and fills the pipe behind them, which nobody reads. */
    private static void blockTheOutputs() throws InterruptedException {
      var written = new AtomicInteger();
      Thread.ofPlatform().daemon().start(() -> {
        synchronized (System.out) {
          synchronized (System.err) {
            try (var output = new FileOutputStream(FileDescriptor.err)) {
              while (true) {
                output.write(new byte[1024]);
                written.incrementAndGet();
              }
            } catch (IOException _) {
              Runtime.getRuntime().halt(1);
            }
          }
        }
      });
      int before;
      do {
        before = written.get();
        Thread.sleep(100);
      } while (before == 0 || before != written.get());
    }

    private static void await(CountDownLatch latch) {
      try {
        latch.await();
      } catch (InterruptedException _) {
        Thread.currentThread().interrupt();
      }
    }
  }

  private Process hangingJava(int missedUntilEnd, int checksForThreeHangs, int hangs, int stuckForGood,
      boolean outputsAreBlocked, boolean rehearsalGetsStuck) throws IOException {
    return hangingJava(missedUntilEnd, checksForThreeHangs, hangs, stuckForGood, outputsAreBlocked,
        rehearsalGetsStuck, 0, 5_000, 100);
  }

  /**
   * Checks less often, and never ends the process at a third hang: when the hang is over, the short delays of a
   * busy computer must not count as hangs. Without a cure the process ends after 25 seconds.
   */
  private Process curableJava(int hangs, boolean outputsAreBlocked, boolean rehearsalGetsStuck,
      int trialsWithoutAnswer, int rehearsalMillis) throws IOException {
    return hangingJava(50, 0, hangs, 0, outputsAreBlocked, rehearsalGetsStuck, trialsWithoutAnswer,
        rehearsalMillis, 500);
  }

  /**
   * @param hangs this many that can be cured, one after the other
   * @param stuckForGood this many threads never go on; 0 for none
   * @param rehearsalGetsStuck until the real watchdog has added carriers
   * @param trialsWithoutAnswer the first ones of the rehearsal. An attempt sends 4 if none is answered, 150 ms
   *     apart, and is incomplete then
   */
  private Process hangingJava(int missedUntilEnd, int checksForThreeHangs, int hangs, int stuckForGood,
      boolean outputsAreBlocked, boolean rehearsalGetsStuck, int trialsWithoutAnswer, int rehearsalMillis,
      int intervalMillis) throws IOException {
    return java(outputsAreBlocked, "-Djdk.virtualThreadScheduler.parallelism=2", "-Djdk.virtualThreadScheduler.maxPoolSize=128",
        Hanging.class.getName(), String.valueOf(missedUntilEnd), String.valueOf(checksForThreeHangs),
        String.valueOf(hangs), String.valueOf(stuckForGood), String.valueOf(outputsAreBlocked),
        String.valueOf(rehearsalGetsStuck), String.valueOf(trialsWithoutAnswer), String.valueOf(rehearsalMillis),
        String.valueOf(intervalMillis));
  }

  /**
   * Starts a JVM that logs every class it loads. The arguments are in a file: the class path is long.
   *
   * @param errorsToAPipe that nobody reads; otherwise to a file
   */
  private Process java(boolean errorsToAPipe, String... arguments) throws IOException {
    String classPath = System.getProperty("java.class.path").replace('\\', '/');
    var lines = new ArrayList<>(List.of("-Xlog:class+load:stdout", "-cp", '"' + classPath + '"'));
    lines.addAll(List.of(arguments));
    Path file = Files.write(directory.resolve("arguments"), lines);
    var builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "@" + file)
        .redirectOutput(directory.resolve("classes.log").toFile());
    if (!errorsToAPipe) {
      builder.redirectError(directory.resolve("errors.log").toFile());
    }
    // The JVM would report them on the error output, which the test compares.
    builder.environment().keySet().removeAll(List.of("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS"));
    return builder.start();
  }

  /** Never without a limit: the process may be the one that hangs. */
  private void waitForTheEnd() throws InterruptedException {
    assertThat(process.waitFor(30, TimeUnit.SECONDS)).as("ended").isTrue();
  }

  private String errorOutput() throws IOException {
    return Files.readString(directory.resolve("errors.log"));
  }

  private List<String> loadedClasses() throws IOException {
    try (var lines = Files.lines(directory.resolve("classes.log"), StandardCharsets.ISO_8859_1)) {
      return lines.filter(l -> l.contains(" source: ")).toList();
    }
  }

  private String diagnosis() {
    boolean running = process.isAlive();
    return part("Process", () -> running ? "still running" : "ended with exit code " + process.exitValue())
        + part("Arguments", () -> String.join(" ", lines("arguments").stream().skip(3).toList())) // not the class path
        + part("Error output", () -> Files.exists(directory.resolve("errors.log"))
            ? first(200, lines("errors.log")) : "a pipe that nobody reads")
        + part("Loaded until the hang began, the end of the list", () -> {
          var loaded = loadedClasses();
          int hang = indexOf(loaded, Hanging.Started.class);
          int end = hang < 0 ? loaded.size() : hang + 1;
          return (hang < 0 ? "it has not begun, " : "") + first(31, loaded.subList(Math.max(0, end - 31), end));
        })
        + part("Loaded after that", () -> {
          var loaded = loadedClasses();
          int hang = indexOf(loaded, Hanging.Started.class);
          return hang < 0 ? "the hang has not begun" : first(100, loaded.subList(hang + 1, loaded.size()));
        })
        + part("Other standard output", () -> first(50,
            lines("classes.log").stream().filter(l -> !l.contains(" source: ")).toList()))
        + (running ? part("Threads", () -> first(400, threadDump())) : "");
  }

  /** A part that fails must hide neither the others nor the failure of the test. */
  private static String part(String title, Callable<String> content) {
    try {
      return "\n\n" + title + ": " + content.call();
    } catch (Throwable t) {
      return "\n\n" + title + ": not available, " + t;
    }
  }

  private static String first(int limit, List<String> lines) {
    return lines.size() + " lines" + (lines.size() > limit ? ", the first " + limit : "")
        + lines.stream().limit(limit).map("\n"::concat).collect(Collectors.joining());
  }

  private List<String> lines(String file) throws IOException {
    return Files.readAllLines(directory.resolve(file), StandardCharsets.ISO_8859_1);
  }

  private List<String> threadDump() throws IOException, InterruptedException {
    var jstack = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "jstack").toString(),
        String.valueOf(process.pid())).redirectErrorStream(true)
        .redirectOutput(directory.resolve("threads.log").toFile()).start();
    jstack.waitFor(10, TimeUnit.SECONDS);
    jstack.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
    return lines("threads.log");
  }

  private static int indexOf(List<String> loaded, Class<?> type) {
    for (int i = 0; i < loaded.size(); i++) {
      if (loaded.get(i).contains(" " + type.getName() + " source: ")) {
        return i;
      }
    }
    return -1;
  }

  private static String text(byte[] line) {
    return new String(line, StandardCharsets.UTF_8);
  }

  private static void eventually(BooleanSupplier condition) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
    while (!condition.getAsBoolean()) {
      assertThat(System.nanoTime()).as("in time").isLessThan(deadline);
      pause(2);
    }
  }

  private static void pause(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
    }
  }
}
