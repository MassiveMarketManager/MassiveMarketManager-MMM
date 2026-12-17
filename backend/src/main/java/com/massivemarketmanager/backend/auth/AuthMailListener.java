package com.massivemarketmanager.backend.auth;

import com.massivemarketmanager.backend.auth.AuthMailEvents.SignUpAttemptOnExistingAccount;
import com.massivemarketmanager.backend.auth.AuthMailEvents.VerificationMailRequested;
import jakarta.annotation.PreDestroy;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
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
 *       logged. Limiting sign-ups per client and address is part of the throttling work.</li>
 * </ul>
 * Log lines never contain the address or the token.
 */
@Slf4j
@Component
class AuthMailListener {

  private final MailService mailService;
  private final ExecutorService executor;

  @Autowired
  AuthMailListener(MailService mailService) {
    this(mailService, new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(100), Thread.ofPlatform().name("auth-mail-", 0).factory(),
        new ThreadPoolExecutor.AbortPolicy()));
  }

  AuthMailListener(MailService mailService, ExecutorService executor) {
    this.mailService = mailService;
    this.executor = executor;
  }

  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
  void onVerificationMail(VerificationMailRequested event) {
    submit("verification", () -> mailService.sendEmailVerification(event.email(), event.token()));
  }

  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
  void onSignUpAttemptOnExistingAccount(SignUpAttemptOnExistingAccount event) {
    submit("existing-account notice", () -> mailService.sendSignUpAttemptNotice(event.email()));
  }

  private void submit(String kind, MailTask task) {
    try {
      executor.execute(() -> {
        try {
          task.send();
        } catch (Exception e) {
          log.warn("Sending the {} e-mail failed: {}", kind, e.getClass().getSimpleName());
        }
      });
    } catch (RejectedExecutionException e) {
      log.warn("The {} e-mail was dropped: the mail queue is full", kind);
    }
  }

  @PreDestroy
  void shutdown() {
    executor.shutdown();
  }

  @FunctionalInterface
  interface MailTask {
    void send() throws Exception;
  }
}
