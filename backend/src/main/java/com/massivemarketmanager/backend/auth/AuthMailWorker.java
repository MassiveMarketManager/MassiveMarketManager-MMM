package com.massivemarketmanager.backend.auth;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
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
 *   <li>Claim: a short transaction locks due rows (other workers skip them), counts the attempt and
 *       schedules the next one with back-off. A crash at any later point means a retry, not a loss.</li>
 *   <li>Send, outside any transaction. For a sign-up link the token is generated only now: an unsent
 *       link never exists in readable form, not even in the database.</li>
 *   <li>Commit: the token's SHA-256 is stored and the row deleted. If the process dies between
 *       sending and this commit, that mail's link stays invalid and the retry sends a new one.</li>
 * </ol>
 * After {@link #MAX_ATTEMPTS} failed attempts a sign-up link is voided, so a mail that could not be
 * delivered does not occupy one of the address's live-link slots. Log lines contain neither the
 * address nor the token, and are throttled: outages and floods can be caused from outside.
 */
@Slf4j
@Component
@RequiredArgsConstructor
class AuthMailWorker {

  static final int MAX_ATTEMPTS = 8;
  private static final int BATCH = 20;
  private static final Duration MAX_BACKOFF = Duration.ofMinutes(30);

  private final AuthMailRepository outbox;
  private final EmailVerificationTokenRepository tokens;
  private final MailService mail;
  private final TransactionOperations transactions;
  private final Clock clock;

  private final ThrottledWarning sendFailed = new ThrottledWarning(log, "Sending an auth e-mail failed");
  private final ThrottledWarning gaveUp = new ThrottledWarning(log, "Gave up sending an auth e-mail");

  /** What the send step needs, read inside the claim transaction. */
  record Claimed(Long id, AuthMail.Kind kind, String recipient, Long tokenId, int attempts) {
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
        int attempt = m.getAttempts() + 1;
        m.setAttempts(attempt);
        m.setNextAttemptAt(now.plus(backoff(attempt)));
        claimed.add(new Claimed(m.getId(), m.getKind(), m.getRecipient(),
            m.getToken() == null ? null : m.getToken().getId(), attempt));
      }
      return claimed;
    });
  }

  void send(Claimed m) {
    try {
      switch (m.kind()) {
        case SIGN_UP_LINK -> sendSignUpLink(m);
        case SIGN_UP_NOTICE -> {
          mail.sendSignUpAttemptNotice(m.recipient());
          transactions.executeWithoutResult(s -> outbox.deleteById(m.id()));
        }
        case ACCOUNT_ACTIVATED -> {
          mail.sendAccountActivated(m.recipient());
          transactions.executeWithoutResult(s -> outbox.deleteById(m.id()));
        }
      }
    } catch (Exception e) {
      sendFailed.occurred(m.kind() + ", attempt " + m.attempts() + ", " + e.getClass().getSimpleName());
      if (m.attempts() >= MAX_ATTEMPTS) {
        giveUp(m);
      }
    }
  }

  private void sendSignUpLink(Claimed m) throws Exception {
    Instant now = clock.instant();
    boolean usable = Boolean.TRUE.equals(transactions.execute(s -> tokens.findById(m.tokenId())
        .filter(t -> !t.isUsed() && t.getExpiresAt().isAfter(now))
        .isPresent()));
    if (!usable) { // used through another link, or expired before it could be sent
      transactions.executeWithoutResult(s -> outbox.deleteById(m.id()));
      return;
    }
    String token = SecureTokens.generate();
    mail.sendEmailVerification(m.recipient(), token);
    transactions.executeWithoutResult(s -> {
      tokens.findById(m.tokenId()).ifPresent(t -> t.setTokenHash(SecureTokens.sha256Hex(token)));
      outbox.deleteById(m.id());
    });
  }

  private void giveUp(Claimed m) {
    gaveUp.occurred(m.kind() + " after " + m.attempts() + " attempts");
    transactions.executeWithoutResult(s -> {
      if (m.tokenId() != null) {
        tokens.findById(m.tokenId()).ifPresent(t -> {
          t.setUsed(true); // frees the address's live-link slot
          t.setUsedAt(clock.instant());
        });
      }
      outbox.deleteById(m.id());
    });
  }

  static Duration backoff(int attempt) {
    Duration d = Duration.ofMinutes(1L << Math.min(attempt - 1, 10));
    return d.compareTo(MAX_BACKOFF) > 0 ? MAX_BACKOFF : d;
  }
}
