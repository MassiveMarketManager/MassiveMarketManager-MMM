package com.massivemarketmanager.backend;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Supplier;
import jdk.management.VirtualThreadSchedulerMXBean;

/**
 * Helps when virtual threads make no progress, and ends the process if that does not work, so that Docker
 * starts it again (#318). Requests and jobs run on virtual threads, on one carrier thread per CPU. Several of
 * them that load classes at the same time can block all carriers and wait for a lock whose owner has none:
 * nothing is answered any more, but the process keeps running. With more carriers the owner can go on. They
 * are added only then: all the time, they would take the CPU from the password hashing. If threads stay stuck
 * for good, the hang comes back every time the carriers are removed: the third one in a short time also ends
 * the process.
 *
 * <p>During a hang a stuck thread can hold any lock, also those of class loading, Logback and System.out. So
 * there are three platform threads. The helper starts virtual threads and changes the number of carriers. The
 * writer writes the lines. Both could block. The counter only sleeps, uses the fields below and ends the
 * process; it never waits for the others without a time limit. {@link #start()} loads all classes for this.
 */
final class HangWatchdog {

  /** Not 0: Docker's "on-failure" would not restart. Not 1 or 3 either: failed start, out of memory. */
  static final int EXIT_CODE = 70;

  static final byte[] ADDED = line("virtual threads make no progress. Carrier threads added.");
  static final byte[] AGAIN = line("virtual threads make no progress again. The added carrier threads are still there.");
  static final byte[] REMOVED = line("virtual threads run again. The added carrier threads are removed.");
  static final byte[] NOT_CURED = line("virtual threads still make no progress. The process ends itself with exit code "
      + EXIT_CODE + ", so that it is started again.");
  static final byte[] THIRD_HANG = line("virtual threads make no progress for the third time in a short time. The "
      + "process ends itself with exit code " + EXIT_CODE + ", so that it is started again.");

  static final byte[] NOT_REHEARSED = line("the rehearsal at the start was not completed. The application "
      + "starts with the watchdog, but some of its classes may not be loaded yet.");

  /** Carriers are added after 10 seconds. The process ends after 30, or at the third hang within 5 minutes. */
  static final Settings PRODUCTION = new Settings(5_000, 2, 6, 2, 60, 64, 5, 2_000, 5_000);

  /** Of the whole JVM: the DevTools call main again with another class loader, which has its own static fields. */
  private static final String STARTED = "hang-watchdog.started";

  private static final long LINE_STEP_MILLIS = 20;
  private static final int MAX_WAITING_LINES = 20;
  private static final int REHEARSAL_ATTEMPTS = 3;

  /**
   * @param missedUntilAdded after this many checks in a row without an answer, a hang begins: carrier threads
   *     are added
   * @param missedUntilEnd after this many the process ends
   * @param answeredUntilRemoved after this many checks in a row with an answer, the added carriers are removed.
   *     More than 1: one answer can be luck while requests are still stuck
   * @param checksForThreeHangs the process ends if the third hang begins at most this many checks after the first
   * @param carriers their number during a hang
   * @param trialPauseMillis between two trial tasks
   * @param lineMillis the process ends after this time, even if the last line is not written
   * @param rehearsalMillis each of the two rehearsals is stopped after this time, all its attempts together
   */
  record Settings(long intervalMillis, int missedUntilAdded, int missedUntilEnd, int answeredUntilRemoved,
      int checksForThreeHangs, int carriers, long trialPauseMillis, long lineMillis, long rehearsalMillis) {
  }

  /** Has the answer run by a virtual thread. */
  interface SignOfLife {
    void ask(Runnable answer);
  }

  /** The number of carrier threads the scheduler of the virtual threads aims at. */
  interface Carriers {
    int get();

    void set(int number);
  }

  /** Each check has its own: a virtual thread that runs late cannot answer the next one. */
  private static final class Question implements Runnable {

    private volatile boolean answered;

    @Override
    public void run() {
      answered = true;
    }
  }

  /** When the last two hangs began, in checks. */
  static final class Hangs {

    private final int checksForThree;
    private long last;
    private long beforeLast;

    Hangs(int checksForThree) {
      this.checksForThree = checksForThree;
      last = beforeLast = -1L - checksForThree; // too long ago for every check from 0 on
    }

    /** @return whether this one is the third in a short time */
    boolean begins(long check) {
      boolean third = check - beforeLast <= checksForThree;
      beforeLast = last;
      last = check;
      return third;
    }
  }

  private final Settings settings;
  private final SignOfLife signOfLife;
  private final Carriers carriers;
  private final OutputStream out;
  private final Runnable end;
  private final Thread helper = Thread.ofPlatform().daemon().name("hang-watchdog-helper").unstarted(this::help);
  private final Thread writer = Thread.ofPlatform().daemon().name("hang-watchdog-writer").unstarted(this::write);
  private final Thread counter = Thread.ofPlatform().daemon().name("hang-watchdog").unstarted(this::count);

  private final ConcurrentLinkedQueue<byte[]> lines = new ConcurrentLinkedQueue<>(); // has no lock
  private volatile Question due; // to be asked by the helper
  private volatile Question hanging; // nobody answers it: the helper has to add carriers
  private volatile boolean calm;
  private volatile byte[] lastLine; // set at the end: no thread starts anything new then
  private volatile boolean lastLineWritten;

  /** The number of carriers before a hang, 0 while none are added. Only for the helper. */
  private int before;

  /** @param carriers null if their number cannot be changed: then only the end of the process is left */
  HangWatchdog(Settings settings, SignOfLife signOfLife, Carriers carriers, OutputStream out, Runnable end) {
    this.settings = settings;
    this.signOfLife = signOfLife;
    this.carriers = carriers;
    this.out = out;
    this.end = end;
  }

  /** Only for the web application: it can end the whole process. */
  static void start() throws InterruptedException {
    start(PRODUCTION, Thread::startVirtualThread, Scheduler::new);
  }

  static void start(Settings settings, SignOfLife virtualThread, Supplier<Carriers> schedulers)
      throws InterruptedException {
    if (System.getProperties().putIfAbsent(STARTED, "true") != null) {
      return; // the first one watches the whole JVM
    }
    // Not System.err: a stuck thread may hold its lock.
    var errorOutput = new FileOutputStream(FileDescriptor.err);
    var halt = new Halt();
    virtualThread.ask(() -> { }); // if this fails, the application must not start: it could answer nothing

    Carriers carriers = null;
    Throwable failure = null;
    try {
      var scheduler = schedulers.get();
      // Loads the classes: the rehearsal does not touch the real number. A real change: the same one loads fewer.
      int normal = scheduler.get();
      scheduler.set(normal + 1);
      scheduler.set(normal);
      carriers = scheduler;
    } catch (Throwable t) { // also an Error: the module jdk.management may be missing
      failure = t;
    }

    // Both ways to the end: no sign of life for too long, and the third hang.
    boolean canChange = carriers != null;
    boolean rehearsed = rehearse(settings, 0, 1, virtualThread, canChange, errorOutput)
        && rehearse(settings, 1_000, 2, virtualThread, canChange, errorOutput);

    var watchdog = new HangWatchdog(settings, virtualThread, carriers, errorOutput, halt);
    if (failure != null) {
      watchdog.say(failed(failure));
    }
    if (!rehearsed) {
      watchdog.say(NOT_REHEARSED);
    }
    watchdog.startThreads();
  }

  /**
   * Goes once through everything that can happen, and so loads every class. Writes 0 bytes and ends nothing.
   *
   * @return false if it was not completed: whatever the reason is, the application must start
   */
  private static boolean rehearse(Settings real, int checksForThreeHangs, int curedHangs, SignOfLife virtualThread,
      boolean canChange, OutputStream out) throws InterruptedException {
    var silent = new OutputStream() {
      @Override
      public void write(int b) {
      }

      @Override
      public void write(byte[] bytes, int offset, int length) throws IOException {
        out.write(bytes, offset, 0);
      }
    };
    // 50: a slow computer does not end it before the carriers are removed again. One answer is enough for that:
    // two in a row, within a millisecond each, might never come there.
    // 10: gives the helper the time to remove the carriers before the next hang begins. With 1, the third hang
    // often came too early.
    var settings = new Settings(1, 10, 50, 1, checksForThreeHangs, 2, 1, real.lineMillis(), 0);
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(real.rehearsalMillis());
    for (int attempt = 0; attempt < REHEARSAL_ATTEMPTS; attempt++) {
      var script = new Rehearsal(virtualThread, canChange, curedHangs);
      var rehearsal = new HangWatchdog(settings, script, canChange ? script : null, silent, () -> { });
      rehearsal.startThreads();
      if (!rehearsal.join(TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()))) {
        rehearsal.stop();
        return false;
      }
      if (script.isComplete()) {
        return true;
      }
    }
    return false;
  }

  void startThreads() {
    writer.start();
    helper.start();
    counter.start();
  }

  /** @return whether all three threads have ended within this time */
  boolean join(long millis) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
    boolean ended = true;
    for (Thread thread : new Thread[] {counter, helper, writer}) {
      ended &= thread.join(Duration.ofNanos(deadline - System.nanoTime()));
    }
    return ended;
  }

  /** Ends the threads, not the process. A thread that is stuck ends when it goes on. */
  void stop() {
    lastLine = new byte[0];
    LockSupport.unpark(helper);
    LockSupport.unpark(writer);
  }

  /** Counts its own checks, not the time: a paused container or a sleeping computer is not a hang. */
  private void count() {
    var hangs = new Hangs(settings.checksForThreeHangs());
    Question question = null;
    long check = 0;
    int missed = 0;
    int answered = 0;
    while (lastLine == null) {
      try {
        Thread.sleep(settings.intervalMillis());
        check++;
        if (question != null && !question.answered) {
          answered = 0;
          calm = false; // the helper can ask again on its own and must not remove the carriers then
          missed++;
          if (missed == settings.missedUntilAdded()) {
            if (hangs.begins(check)) {
              endProcess(THIRD_HANG);
              return;
            }
            hanging = question;
            LockSupport.unpark(helper);
          }
          if (missed >= settings.missedUntilEnd()) {
            endProcess(NOT_CURED);
            return;
          }
        } else {
          missed = 0;
          calm = ++answered >= settings.answeredUntilRemoved();
          question = new Question();
          due = question;
          LockSupport.unpark(helper);
        }
      } catch (Throwable t) { // an error in here says nothing about the application: report it and go on
        say(failed(t));
      }
    }
  }

  private void endProcess(byte[] line) throws InterruptedException {
    try {
      lastLine = line;
      LockSupport.unpark(helper);
      LockSupport.unpark(writer);
      for (long waited = 0; waited < settings.lineMillis() && !lastLineWritten; waited += LINE_STEP_MILLIS) {
        Thread.sleep(LINE_STEP_MILLIS);
      }
    } finally { // the counter does not check again after this, so nothing else would end the process
      end.run();
    }
  }

  /** If this thread gets stuck, no question is answered any more, and the counter ends the process. */
  private void help() {
    while (lastLine == null) {
      Question stuck = hanging;
      Question next = due;
      if (stuck != null) {
        hanging = null;
        addCarriers(stuck);
      } else if (next != null) {
        due = null;
        if (calm) {
          removeCarriers();
        }
        ask(next);
      } else {
        LockSupport.park(this);
      }
    }
  }

  private void ask(Question question) {
    try {
      signOfLife.ask(question);
    } catch (OutOfMemoryError e) {
      // No thread could be started: the application cannot do it either. Stays unanswered, asked again.
      say(failed(e));
      LockSupport.parkNanos(this, TimeUnit.MILLISECONDS.toNanos(settings.intervalMillis()));
      due = question;
    } catch (Throwable t) { // an error in here is no hang: report it, the next check asks again
      say(failed(t));
      question.run();
    }
  }

  private void addCarriers(Question question) {
    if (carriers == null) {
      return; // reported at the start
    }
    try {
      int current = carriers.get();
      if (before != 0) {
        say(AGAIN);
      } else if (current < settings.carriers()) {
        carriers.set(settings.carriers());
        before = current;
        say(ADDED);
      }
      // The scheduler starts a carrier only when a task arrives. If all tasks come from the same thread, it
      // starts too few of them when many virtual threads are stuck.
      Runnable trial = () -> tryToAnswer(question);
      for (int sent = 0; sent < 2 * settings.carriers() && !question.answered; sent++) {
        Thread.ofPlatform().daemon().name("hang-watchdog-trial").start(trial);
        Thread.sleep(settings.trialPauseMillis());
      }
    } catch (Throwable t) { // the counter still ends the process
      say(failed(t));
    }
  }

  private void tryToAnswer(Question question) {
    try {
      signOfLife.ask(question);
    } catch (Throwable t) { // uncaught, it would be written to System.err
      say(failed(t));
    }
  }

  private void removeCarriers() {
    if (before == 0) {
      return;
    }
    try {
      carriers.set(before);
      before = 0;
      say(REMOVED);
    } catch (Throwable t) { // tried again at the next check
      say(failed(t));
    }
  }

  /** Never waits for the output. While it is stuck, only the first lines are kept. */
  private void say(byte[] line) {
    if (lines.size() < MAX_WAITING_LINES) {
      lines.add(line);
      LockSupport.unpark(writer);
    }
  }

  private void write() {
    while (true) {
      byte[] line = lines.poll();
      if (line != null) {
        write(line);
      } else if (lastLine != null) {
        write(lastLine);
        lastLineWritten = true;
        return;
      } else {
        LockSupport.park(this);
      }
    }
  }

  private void write(byte[] line) {
    try {
      out.write(line, 0, line.length);
    } catch (IOException | RuntimeException _) {
      // Nowhere left to report it; the watchdog works without its output.
    }
  }

  private static byte[] failed(Throwable t) {
    return line("an error of its own, it goes on: ".concat(t.toString()));
  }

  private static byte[] line(String text) {
    return "HangWatchdog: ".concat(text).concat("\n").getBytes(StandardCharsets.UTF_8);
  }

  static final class Scheduler implements Carriers {

    private final VirtualThreadSchedulerMXBean bean =
        ManagementFactory.getPlatformMXBean(VirtualThreadSchedulerMXBean.class);

    @Override
    public int get() {
      return bean.getParallelism();
    }

    @Override
    public void set(int number) {
      bean.setParallelism(number);
    }
  }

  /**
   * Hangs until carriers are added, then answers until they are removed; after the cured hangs one that stays.
   * Only counts the changes: a rehearsal that was stuck and goes on during a real hang must not be able to take
   * the carriers away from the real watchdog.
   */
  private static final class Rehearsal implements SignOfLife, Carriers {

    private final SignOfLife virtualThread;
    private final boolean canChange;
    private final int curedHangs;
    private volatile int changes;

    Rehearsal(SignOfLife virtualThread, boolean canChange, int curedHangs) {
      this.virtualThread = virtualThread;
      this.canChange = canChange;
      this.curedHangs = curedHangs;
    }

    /**
     * Only for a watchdog whose threads have ended: that was its last step. The carriers are removed only after a
     * trial task was answered, so the last removal stands for all steps before it.
     */
    boolean isComplete() {
      return !canChange || changes >= 2 * curedHangs;
    }

    @Override
    public void ask(Runnable answer) {
      if (changes % 2 == 1 && changes < 2 * curedHangs) { // odd: carriers are added
        virtualThread.ask(answer);
      }
    }

    @Override
    public int get() {
      return 1;
    }

    @Override
    public void set(int number) {
      changes++;
    }
  }

  private static final class Halt implements Runnable {

    private final Runtime runtime = Runtime.getRuntime();

    /** Adding a hook loads the class that also ends the process. */
    Halt() {
      var hook = new Thread(() -> { });
      runtime.addShutdownHook(hook);
      runtime.removeShutdownHook(hook);
    }

    /** Not exit(): shutdown hooks could wait for the stuck threads. */
    @Override
    public void run() {
      runtime.halt(EXIT_CODE);
    }
  }
}
