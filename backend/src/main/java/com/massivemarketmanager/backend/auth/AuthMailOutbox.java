package com.massivemarketmanager.backend.auth;

import java.time.Clock;
import java.time.Instant;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Puts auth mails into the outbox. Always within the caller's transaction (MANDATORY): the mail
 * exists exactly when the change that needs it is committed. {@link AuthMailWorker} sends them.
 */
@Component
@RequiredArgsConstructor
class AuthMailOutbox {

  private final AuthMailRepository outbox;
  private final Clock clock;

  @Transactional(propagation = Propagation.MANDATORY)
  public void signUpLink(EmailVerificationToken token) {
    add(AuthMail.Kind.SIGN_UP_LINK, token.getUser().getEmail(), token);
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void invitationLink(EmailVerificationToken token) {
    add(AuthMail.Kind.INVITATION_LINK, token.getUser().getEmail(), token);
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void signUpNotice(String email) {
    add(AuthMail.Kind.SIGN_UP_NOTICE, email, null);
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void accountActivated(String email) {
    add(AuthMail.Kind.ACCOUNT_ACTIVATED, email, null);
  }

  private void add(AuthMail.Kind kind, String recipient, EmailVerificationToken token) {
    Instant now = clock.instant();
    outbox.save(AuthMail.builder().kind(kind).recipient(recipient).token(token)
        .createdAt(now).nextAttemptAt(now).attempts(0).build());
  }
}
