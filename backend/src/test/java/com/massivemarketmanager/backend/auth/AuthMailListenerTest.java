package com.massivemarketmanager.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.massivemarketmanager.backend.auth.AuthMailEvents.SignUpAttemptOnExistingAccount;
import com.massivemarketmanager.backend.auth.AuthMailEvents.VerificationMailRequested;
import jakarta.mail.MessagingException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.mail.MailSendException;

@ExtendWith(OutputCaptureExtension.class)
class AuthMailListenerTest {

  private final MailService mail = mock(MailService.class);

  /** Runs tasks on the calling thread, so the test sees their effect at once. */
  private static ExecutorService direct() {
    var executor = mock(ExecutorService.class);
    org.mockito.Mockito.doAnswer(inv -> {
      ((Runnable) inv.getArgument(0)).run();
      return null;
    }).when(executor).execute(any());
    return executor;
  }

  @Test
  void sendsTheMails() throws Exception {
    var listener = new AuthMailListener(mail, direct());

    listener.onVerificationMail(new VerificationMailRequested("alice@example.com", "tok"));
    listener.onSignUpAttemptOnExistingAccount(new SignUpAttemptOnExistingAccount("bob@example.com"));

    verify(mail).sendEmailVerification("alice@example.com", "tok");
    verify(mail).sendSignUpAttemptNotice("bob@example.com");
  }

  @Test
  void aFailingMailIsLoggedWithoutAddressOrTokenAndDoesNotPropagate(CapturedOutput output) throws Exception {
    doThrow(new MailSendException("connection refused to smtp for alice@example.com"))
        .when(mail).sendEmailVerification(anyString(), anyString());
    doThrow(new MessagingException("bad address bob@example.com"))
        .when(mail).sendSignUpAttemptNotice(anyString());
    var listener = new AuthMailListener(mail, direct());

    assertThatCode(() -> {
      listener.onVerificationMail(new VerificationMailRequested("alice@example.com", "secret-token"));
      listener.onSignUpAttemptOnExistingAccount(new SignUpAttemptOnExistingAccount("bob@example.com"));
    }).doesNotThrowAnyException();

    assertThat(output.getAll())
        .contains("Sending the verification e-mail failed")
        .doesNotContain("alice@example.com", "bob@example.com", "secret-token");
  }

  @Test
  void aFullQueueDropsTheMailInsteadOfFailingTheRequest(CapturedOutput output) {
    var full = mock(ExecutorService.class);
    doThrow(new RejectedExecutionException()).when(full).execute(any());
    var listener = new AuthMailListener(mail, full);

    assertThatCode(() -> listener.onVerificationMail(
        new VerificationMailRequested("alice@example.com", "tok"))).doesNotThrowAnyException();
    assertThat(output.getAll()).contains("mail queue is full").doesNotContain("alice@example.com");
  }
}
