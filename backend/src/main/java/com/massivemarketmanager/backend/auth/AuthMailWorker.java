package com.massivemarketmanager.backend.auth;

import static com.massivemarketmanager.backend.user.AccountStatus.PENDING;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Limit;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionOperations;

/**
 * Sends the mails of the outbox ({@link AuthMailOutbox}).
 *
 * <ol>
 *   <li>Claim: a short transaction locks due rows (other workers skip them), marks them with this
 *       claim and leases them for {@link #LEASE}. A crash at any later point means the row is
 *       claimed again after the lease, not lost.</li>
 *   <li>Send, outside any transaction. The token of a sign-up link or an invitation is generated only
 *       now: an unsent link never exists in readable form, not even in the database. A link is not
 *       sent if it can no longer be used (used, revoked, expired, account no longer pending, or a
 *       sign-up link while public sign-up is closed).</li>
 *   <li>Complete: the token's SHA-256 is stored, its lifetime starts (so the link is valid as long
 *       as the mail says) and the row is deleted, all only if the row still carries this claim. If
 *       the process dies before this commit, or another worker claimed the row after the lease, that
 *       mail's link stays invalid and a later attempt sends a new one. An invitation revoked while
 *       its mail was being sent stays void.</li>
 * </ol>
 * Only real failures count as attempts. After {@link #MAX_ATTEMPTS} of them the sign-up link or
 * invitation is voided, so a mail that could not be delivered does not occupy one of the address's
 * live-link slots. Log lines contain neither the address nor the token, and are throttled: outages and floods
 * can be caused from outside.
 */
@Slf4j
@Component
@RequiredArgsConstructor
class AuthMailWorker {

  static final int MAX_ATTEMPTS = 8;
  /** Rows claimed at once. They are sent one after another, so a batch must end well within the lease. */
  static final int BATCH = 5;
  /** Other workers leave a claimed row alone this long. One mail takes at most about 30 s (SMTP timeouts). */
  static final Duration LEASE = Duration.ofMinutes(10);
  private static final Duration MAX_BACKOFF = Duration.ofMinutes(30);

  private final AuthMailRepository outbox;
  private final EmailVerificationTokenRepository tokens;
  private final MailService mail;
  private final TransactionOperations transactions;
  private final PublicSignUp publicSignUp;
  private final Clock clock;

  private final ThrottledWarning sendFailed = new ThrottledWarning(log, "Sending an auth e-mail failed");
  private final ThrottledWarning gaveUp = new ThrottledWarning(log, "Gave up sending an auth e-mail");

  /** What the send step needs, read inside the claim transaction. */
  record Claimed(Long id, AuthMail.Kind kind, String recipient, Long tokenId, UUID claimId) {
    @Override
    public String toString() {
      return "Claimed[id=" + id + ", kind=" + kind + "]"; // no address
    }
  }

  @Scheduled(fixedDelayString = "${app.auth.mail-outbox-poll:PT2S}")
  public void sendDue() {
    for (Claimed claimed : claimBatch()) {
      send(claimed);
    }
  }

  List<Claimed> claimBatch() {
    return transactions.execute(status -> {
      Instant now = clock.instant();
      List<Claimed> claimed = new ArrayList<>();
      for (AuthMail m : outbox.lockDue(now, Limit.of(BATCH))) {
        UUID claim = UUID.randomUUID();
        m.setClaimId(claim);
        m.setNextAttemptAt(now.plus(LEASE));
        claimed.add(new Claimed(m.getId(), m.getKind(), m.getRecipient(),
            m.getToken() == null ? null : m.getToken().getId(), claim));
      }
      return claimed;
    });
  }

  void send(Claimed m) {
    try {
      switch (m.kind()) {
        case SIGN_UP_LINK, INVITATION_LINK -> sendLink(m);
        case SIGN_UP_NOTICE -> {
          mail.sendSignUpAttemptNotice(m.recipient());
          complete(m, null);
        }
        case ACCOUNT_ACTIVATED -> {
          mail.sendAccountActivated(m.recipient());
          complete(m, null);
        }
      }
    } catch (Exception e) {
      failed(m, e);
    }
  }

  private void sendLink(Claimed m) throws Exception {
    Instant now = clock.instant();
    boolean usable = Boolean.TRUE.equals(transactions.execute(s -> tokens.findById(m.tokenId())
        .filter(t -> !t.isUsed() && t.getExpiresAt().isAfter(now) && t.getUser().getAccountStatus() == PENDING
            && publicSignUp.accepts(t.getPurpose()))
        .isPresent()));
    if (!usable) { // void, expired before it could be sent, blocked/deleted, or public sign-up closed
      complete(m, null);
      return;
    }
    String token = SecureTokens.generate();
    if (m.kind() == AuthMail.Kind.INVITATION_LINK) {
      mail.sendInvitation(m.recipient(), token);
    } else {
      mail.sendEmailVerification(m.recipient(), token);
    }
    complete(m, token);
  }

  /** Stores the sent link (if any) and deletes the row, if the row still carries this claim. */
  private void complete(Claimed m, String token) {
    transactions.executeWithoutResult(s -> ownRow(m).ifPresent(row -> {
      if (token != null) {
        // Changes nothing if the link was voided while its mail was being sent.
        tokens.markSent(m.tokenId(), SecureTokens.sha256Hex(token),
            clock.instant().plus(VerificationService.lifetime(row.getToken().getPurpose())));
      }
      outbox.delete(row);
    }));
  }

  /** Counts a real failure: retry later with back-off, or give up after the last attempt. */
  private void failed(Claimed m, Exception e) {
    Integer attempts;
    try {
      attempts = transactions.execute(s -> ownRow(m).map(row -> {
        int attempt = row.getAttempts() + 1;
        if (attempt >= MAX_ATTEMPTS) {
          if (row.getToken() != null) {
            row.getToken().setUsed(true); // frees the address's live-link slot
            row.getToken().setUsedAt(clock.instant());
          }
          outbox.delete(row);
        } else {
          row.setAttempts(attempt);
          row.setClaimId(null);
          row.setNextAttemptAt(clock.instant().plus(backoff(attempt)));
        }
        return attempt;
      }).orElse(null));
    } catch (RuntimeException recordingFailed) {
      attempts = null; // e.g. database down: the row is claimed again after the lease
    }
    sendFailed.occurred(m.kind() + ", attempt " + attempts + ", " + e.getClass().getSimpleName());
    if (attempts != null && attempts >= MAX_ATTEMPTS) {
      gaveUp.occurred(m.kind() + " after " + attempts + " attempts");
    }
  }

  private Optional<AuthMail> ownRow(Claimed m) {
    return outbox.findById(m.id()).filter(row -> m.claimId().equals(row.getClaimId()));
  }

  static Duration backoff(int attempt) {
    Duration d = Duration.ofMinutes(1L << Math.min(attempt - 1, 10));
    return d.compareTo(MAX_BACKOFF) > 0 ? MAX_BACKOFF : d;
  }
}
