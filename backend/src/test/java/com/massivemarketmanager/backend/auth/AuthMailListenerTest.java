package com.massivemarketmanager.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.massivemarketmanager.backend.auth.AuthMailEvents.AccountActivated;
import com.massivemarketmanager.backend.auth.AuthMailEvents.SignUpAttemptOnExistingAccount;
import com.massivemarketmanager.backend.auth.AuthMailEvents.VerificationMailRequested;
import jakarta.mail.MessagingException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.mail.MailSendException;

@ExtendWith(OutputCaptureExtension.class)
class AuthMailListenerTest {

  private static final Executor DIRECT = Runnable::run; // runs on the calling thread
  private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-17T12:00:00Z"), ZoneOffset.UTC);

  private final MailService mail = mock(MailService.class);

  @Test
  void sendsTheMails() throws Exception {
    var listener = new AuthMailListener(mail, DIRECT, CLOCK);

    listener.onVerificationMail(new VerificationMailRequested("alice@example.com", "tok"));
    listener.onSignUpAttemptOnExistingAccount(new SignUpAttemptOnExistingAccount("bob@example.com"));
    listener.onAccountActivated(new AccountActivated("carol@example.com"));

    verify(mail).sendEmailVerification("alice@example.com", "tok");
    verify(mail).sendSignUpAttemptNotice("bob@example.com");
    verify(mail).sendAccountActivated("carol@example.com");
  }

  /** Repeated sign-ups on an active address must not flood its owner with notices. */
  @Test
  void atMostOneNoticePerAddressPerInterval(CapturedOutput output) throws Exception {
    var now = new Instant[] {CLOCK.instant()};
    Clock clock = new Clock() {
      @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
      @Override public Clock withZone(java.time.ZoneId zone) { return this; }
      @Override public Instant instant() { return now[0]; }
    };
    var listener = new AuthMailListener(mail, DIRECT, clock);
    var event = new SignUpAttemptOnExistingAccount("bob@example.com");

    for (int i = 0; i < 20; i++) {
      listener.onSignUpAttemptOnExistingAccount(event);
    }
    listener.onSignUpAttemptOnExistingAccount(new SignUpAttemptOnExistingAccount("carol@example.com"));
    verify(mail, times(1)).sendSignUpAttemptNotice("bob@example.com");
    verify(mail, times(1)).sendSignUpAttemptNotice("carol@example.com");
    // Skipped notices are not logged at INFO or above: anyone can trigger them.
    assertThat(output.getAll()).doesNotContain("notice skipped");

    now[0] = now[0].plus(AuthMailListener.NOTICE_INTERVAL);
    listener.onSignUpAttemptOnExistingAccount(event);
    verify(mail, times(2)).sendSignUpAttemptNotice("bob@example.com");
  }

  @Test
  void failingMailsAreLoggedOnceWithoutAddressOrTokenAndDoNotPropagate(CapturedOutput output) throws Exception {
    doThrow(new MailSendException("connection refused to smtp for alice@example.com"))
        .when(mail).sendEmailVerification(anyString(), anyString());
    doThrow(new MessagingException("bad address bob@example.com"))
        .when(mail).sendSignUpAttemptNotice(anyString());
    var listener = new AuthMailListener(mail, DIRECT, CLOCK);

    assertThatCode(() -> {
      for (int i = 0; i < 50; i++) {
        listener.onVerificationMail(new VerificationMailRequested("alice@example.com", "secret-token"));
      }
      listener.onSignUpAttemptOnExistingAccount(new SignUpAttemptOnExistingAccount("bob@example.com"));
    }).doesNotThrowAnyException();

    assertThat(output.getAll())
        .contains("Sending an auth e-mail failed (verification, MailSendException")
        .doesNotContain("alice@example.com", "bob@example.com", "secret-token");
    // 51 failures, one line within the interval
    assertThat(output.getAll().split("Sending an auth e-mail failed", -1)).hasSize(2);
  }

  @Test
  void aFullQueueDropsTheMailInsteadOfFailingTheRequest(CapturedOutput output) {
    Executor full = task -> {
      throw new RejectedExecutionException();
    };
    var listener = new AuthMailListener(mail, full, CLOCK);

    assertThatCode(() -> listener.onVerificationMail(
        new VerificationMailRequested("alice@example.com", "tok"))).doesNotThrowAnyException();
    assertThat(output.getAll()).contains("mail queue is full").doesNotContain("alice@example.com");
  }
}
