package com.massivemarketmanager.backend.auth;

import com.massivemarketmanager.backend.auth.AuthMailEvents.AccountActivated;
import com.massivemarketmanager.backend.auth.AuthMailEvents.SignUpAttemptOnExistingAccount;
import com.massivemarketmanager.backend.auth.AuthMailEvents.VerificationMailRequested;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Sends sign-up mails after the transaction has committed, on a small bounded pool of its own.
 *
 * <ul>
 *   <li>Asynchronous: the sign-up response does not wait for SMTP, so its timing does not reveal
 *       whether a mail was sent (that is, whether the address was new).</li>
 *   <li>After commit: no mail for a registration that was rolled back, and a mail failure cannot
 *       roll back or fail the sign-up.</li>
 *   <li>Bounded: a flood of sign-ups cannot queue unlimited work; excess mails are dropped and
 *       logged. On shutdown queued mails are still sent (up to a time limit).</li>
 *   <li>Notices to existing accounts: at most one per address per {@link #NOTICE_INTERVAL}, so
 *       repeated sign-ups cannot flood an owner's inbox. Verification mails are bounded by the
 *       live attempts per address (VerificationService).</li>
 * </ul>
 * Log lines never contain the address or the token.
 */
@Slf4j
@Component
class AuthMailListener implements DisposableBean {

  static final Duration NOTICE_INTERVAL = Duration.ofMinutes(15);
  private static final int MAX_TRACKED_ADDRESSES = 10_000;

  private final MailService mailService;
  private final Executor executor;
  private final Clock clock;
  /** SHA-256 of the address → time of the last notice; bounded, oldest entries dropped first. */
  private final Map<String, Instant> lastNotice = new LinkedHashMap<>(16, 0.75f, false) {
    @Override
    protected boolean removeEldestEntry(Map.Entry<String, Instant> eldest) {
      return size() > MAX_TRACKED_ADDRESSES;
    }
  };

  @Autowired
  AuthMailListener(MailService mailService) {
    this(mailService, mailExecutor(), Clock.systemUTC());
  }

  AuthMailListener(MailService mailService, Executor executor, Clock clock) {
    this.mailService = mailService;
    this.executor = executor;
    this.clock = clock;
  }

  private static ThreadPoolTaskExecutor mailExecutor() {
    var pool = new ThreadPoolTaskExecutor();
    pool.setCorePoolSize(2);
    pool.setMaxPoolSize(2);
    pool.setQueueCapacity(100);
    pool.setThreadNamePrefix("auth-mail-");
    pool.setWaitForTasksToCompleteOnShutdown(true);
    pool.setAwaitTerminationSeconds(30);
    pool.initialize();
    return pool;
  }

  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
  void onVerificationMail(VerificationMailRequested event) {
    submit("verification", () -> mailService.sendEmailVerification(event.email(), event.token()));
  }

  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
  void onSignUpAttemptOnExistingAccount(SignUpAttemptOnExistingAccount event) {
    if (!noticeAllowed(event.email())) {
      // DEBUG only: anyone can trigger this, so it must not grow the log at normal levels.
      log.debug("Existing-account notice skipped: one was sent recently");
      return;
    }
    submit("existing-account notice", () -> mailService.sendSignUpAttemptNotice(event.email()));
  }

  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
  void onAccountActivated(AccountActivated event) {
    submit("account activated", () -> mailService.sendAccountActivated(event.email()));
  }

  private synchronized boolean noticeAllowed(String email) {
    String key = SecureTokens.sha256Hex(email);
    Instant now = clock.instant();
    Instant last = lastNotice.get(key);
    if (last != null && last.plus(NOTICE_INTERVAL).isAfter(now)) {
      return false;
    }
    lastNotice.remove(key); // re-insert at the end, so the map drops the least recent first
    lastNotice.put(key, now);
    return true;
  }

  // Throttled: both can be driven from outside (sign-up floods, unreachable SMTP), so the log must
  // not grow with them; the counter in each line keeps the signal for monitoring.
  private final ThrottledWarning mailFailed = new ThrottledWarning(log, "Sending an auth e-mail failed");
  private final ThrottledWarning queueFull =
      new ThrottledWarning(log, "An auth e-mail was dropped: the mail queue is full");

  private void submit(String kind, MailTask task) {
    try {
      executor.execute(() -> {
        try {
          task.send();
        } catch (Exception e) {
          mailFailed.occurred(kind + ", " + e.getClass().getSimpleName());
        }
      });
    } catch (RejectedExecutionException _) { // incl. Spring's TaskRejectedException
      queueFull.occurred(kind);
    }
  }

  @Override
  public void destroy() {
    if (executor instanceof ThreadPoolTaskExecutor pool) {
      pool.shutdown(); // waits for queued mails, see mailExecutor()
    }
  }

  @FunctionalInterface
  interface MailTask {
    void send() throws Exception;
  }
}
