package com.massivemarketmanager.backend.auth;

import com.massivemarketmanager.backend.user.AccountStatus;
import com.massivemarketmanager.backend.user.EmailAddresses;
import com.massivemarketmanager.backend.user.User;
import com.massivemarketmanager.backend.user.UserRepository;
import java.time.Clock;
import java.time.Instant;
import lombok.RequiredArgsConstructor;
import org.springframework.transaction.support.TransactionOperations;

/**
 * Invites people and revokes invitations (#244). Deliberately no Spring stereotype: only the one-shot
 * command has this bean ({@link InvitationContext}), so nothing in the web application can invite.
 *
 * <p>Account, link, queued mail and {@link SecurityEvent} are written in one transaction.
 */
@RequiredArgsConstructor
class InvitationService {

  enum Outcome {
    INVITED, REVOKED, ALREADY_ACTIVE, TWO_VALID_LINKS, BLOCKED, DELETED, NOTHING_TO_REVOKE,
    /** A sign-up or another invitation of the address is running. */
    BUSY
  }

  private final UserRepository users;
  private final EmailVerificationTokenRepository tokens;
  private final AuthMailOutbox mails;
  private final SecurityEventRepository events;
  private final TransactionOperations transactions;
  private final Clock clock;

  /** @param email in the form of {@link EmailAddresses#normalize} */
  Outcome invite(String email) {
    return transactions.execute(status -> {
      // The same locks in the same order as sign-up (AuthService).
      if (!users.tryLockSignUp(email)) {
        return Outcome.BUSY;
      }
      User user = users.findByEmailForUpdate(email)
          .orElseGet(() -> users.saveAndFlush(User.builder().email(email).build()));
      return switch (user.getAccountStatus()) {
        case ACTIVE -> Outcome.ALREADY_ACTIVE;
        case BLOCKED -> Outcome.BLOCKED;
        case DELETED -> Outcome.DELETED;
        case PENDING -> issueLink(user);
      };
    });
  }

  private Outcome issueLink(User user) {
    Instant now = clock.instant();
    // Only invitations count: whoever signs an address up again and again must not block them.
    if (tokens.countLive(user, TokenPurpose.INVITATION, now, VerificationService.MAX_FAILED_CHECKS,
        VerificationService.MAX_PASSWORD_LOOKUPS) >= VerificationService.MAX_LIVE_LINKS) {
      return Outcome.TWO_VALID_LINKS;
    }
    mails.invitationLink(tokens.save(VerificationService.newLink(user, TokenPurpose.INVITATION, now)));
    events.save(new SecurityEvent(SecurityEvent.Kind.INVITED, user.getId(), now));
    return Outcome.INVITED;
  }

  /**
   * Voids every invitation of the address that works or still could, also one whose mail is queued or
   * being sent. The row lock decides between this and a simultaneous confirmation.
   *
   * @param email in the form of {@link EmailAddresses#normalize}
   */
  Outcome revoke(String email) {
    return transactions.execute(status -> {
      User user = users.findByEmailForUpdate(email).orElse(null);
      if (user == null) {
        return Outcome.NOTHING_TO_REVOKE;
      }
      if (user.getAccountStatus() == AccountStatus.ACTIVE) {
        return Outcome.ALREADY_ACTIVE;
      }
      Instant now = clock.instant();
      if (tokens.voidOpenTokens(user, TokenPurpose.INVITATION, now) == 0) {
        return Outcome.NOTHING_TO_REVOKE;
      }
      events.save(new SecurityEvent(SecurityEvent.Kind.INVITATION_REVOKED, user.getId(), now));
      return Outcome.REVOKED;
    });
  }
}
