package com.massivemarketmanager.backend.auth;

import com.massivemarketmanager.backend.auth.AuthMailEvents.AccountActivated;
import com.massivemarketmanager.backend.user.User;
import com.massivemarketmanager.backend.user.UserRepository;
import jakarta.security.auth.message.AuthException;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionOperations;

import static com.massivemarketmanager.backend.user.AccountStatus.ACTIVE;
import static com.massivemarketmanager.backend.user.AccountStatus.PENDING;

/**
 * Sign-up links (design D16 of #102): a sign-up only proves access to the mailbox; whoever holds
 * a link from that mailbox chooses the password. Until then the account has no password.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class VerificationService {

  /** Long enough for slow mail and typing a password; NIST SP 800-63B-4 allows up to 24 h. */
  static final Duration TOKEN_LIFETIME = Duration.ofMinutes(60);

  /**
   * Live sign-up links per address. Beyond this no new link is created and none is evicted. This
   * only limits mail: every unexpired link in the owner's inbox works for the owner, also links
   * that someone else triggered, so nobody can lock an address out.
   */
  static final int MAX_LIVE_ATTEMPTS = 3;

  /** Sign-up mails per address and day, so nobody can flood an inbox. */
  static final int MAX_MAILS_PER_DAY = 6;

  /** Wrong e-mail addresses entered with one link before it stops working. */
  static final int MAX_FAILED_CHECKS = 5;

  private final EmailVerificationTokenRepository repo;
  private final UserRepository users;
  private final PasswordEncoder passwordEncoder;
  private final TransactionOperations transactions;
  private final ApplicationEventPublisher events;

  private final ThrottledWarning limitReached =
      new ThrottledWarning(log, "Sign-up mail limit reached: no new link");

  /**
   * Records a sign-up attempt and returns the token for the mail, or empty when the address
   * already has {@link #MAX_LIVE_ATTEMPTS} live links or got {@link #MAX_MAILS_PER_DAY} mails in
   * the last day. Only the token's SHA-256 is stored. Runs inside the caller's transaction, which
   * holds the lock on the user row.
   */
  public Optional<String> issueToken(User user) {
    Instant now = Instant.now();
    if (repo.countLive(user, TokenPurpose.SIGN_UP, now) >= MAX_LIVE_ATTEMPTS
        || repo.countCreatedSince(user, TokenPurpose.SIGN_UP, now.minus(Duration.ofDays(1))) >= MAX_MAILS_PER_DAY) {
      limitReached.occurred("user id " + user.getId());
      return Optional.empty();
    }
    String token = SecureTokens.generate();
    var t = new EmailVerificationToken();
    t.setTokenHash(SecureTokens.sha256Hex(token));
    t.setPurpose(TokenPurpose.SIGN_UP);
    t.setUser(user);
    t.setCreatedAt(now);
    t.setExpiresAt(now.plus(TOKEN_LIFETIME));
    repo.save(t);
    return Optional.of(token);
  }

  /**
   * Whether a link can still be used, without using it: lets the page say "expired" or "already
   * confirmed" before the user types a password. Reveals nothing but the state of a link the
   * caller already holds.
   */
  public void check(String token) throws AuthException {
    usableToken(token);
  }

  /**
   * Confirms the address and sets the password chosen by the link holder.
   *
   * <p>Order matters: the password policy is checked by request validation before this runs; the
   * token is looked up first (a cheap read), so nobody can make the server hash passwords without
   * a valid link; the password is hashed outside the transaction; the transaction then locks the
   * user row and checks everything again, so two submissions or two links cannot both succeed.
   *
   * <p>The e-mail address must be entered too and must match the account: a link that leaked
   * without the mailbox (synced history, screenshot, URL scanners) is useless on its own. After
   * {@link #MAX_FAILED_CHECKS} wrong addresses the link stops working.
   */
  public void verify(String token, String email, String rawPassword) throws AuthException {
    var t = usableToken(token);
    if (!normalizeEmail(email).equals(t.getUser().getEmail())) {
      recordFailedCheck(t.getId());
      throw new AuthException("INVALID_LINK_OR_EMAIL");
    }

    String passwordHash = passwordEncoder.encode(rawPassword);

    AuthException failure = transactions.execute(status -> {
      var user = users.findByIdForUpdate(t.getUser().getId()).orElseThrow();
      var fresh = repo.findById(t.getId()).orElse(null);
      AuthException problem = problemWith(fresh, user, Instant.now());
      if (problem != null) {
        return problem;
      }
      user.setPasswordHash(passwordHash);
      user.setAccountStatus(ACTIVE);
      fresh.setUsed(true);
      fresh.setUsedAt(Instant.now());
      repo.voidOtherTokens(user, TokenPurpose.SIGN_UP, fresh.getId(), Instant.now());
      events.publishEvent(new AccountActivated(user.getEmail()));
      return null;
    });
    if (failure != null) {
      throw failure;
    }
  }

  private EmailVerificationToken usableToken(String token) throws AuthException {
    var t = repo.findByTokenHashWithUser(SecureTokens.sha256Hex(token == null ? "" : token)).orElse(null);
    AuthException problem = problemWith(t, t == null ? null : t.getUser(), Instant.now());
    if (problem != null) {
      throw problem;
    }
    return t;
  }

  /** Why a sign-up link cannot be used now, or null. Codes only for the holder of the link. */
  private static AuthException problemWith(EmailVerificationToken t, User user, Instant now) {
    if (t == null || t.getPurpose() != TokenPurpose.SIGN_UP || t.getFailedChecks() >= MAX_FAILED_CHECKS) {
      return new AuthException("INVALID_LINK");
    }
    if (user.getAccountStatus() == ACTIVE && t.isUsed()) {
      return new AuthException("ALREADY_CONFIRMED"); // "sign in instead"
    }
    if (t.isUsed() || user.getAccountStatus() != PENDING) {
      return new AuthException("INVALID_LINK");
    }
    if (t.getExpiresAt().isBefore(now)) {
      return new AuthException("LINK_EXPIRED");
    }
    return null;
  }

  private void recordFailedCheck(Long tokenId) {
    transactions.executeWithoutResult(status ->
        repo.findById(tokenId).ifPresent(t -> t.setFailedChecks(t.getFailedChecks() + 1)));
  }

  private static String normalizeEmail(String email) {
    return email == null ? "" : email.trim().toLowerCase(Locale.ROOT);
  }

  /** Tokens are kept for a day (daily mail limit, "already confirmed"), then removed here. */
  @Scheduled(fixedDelayString = "PT1H", initialDelayString = "PT5M")
  @Transactional
  public void deleteOldTokens() {
    repo.deleteCreatedBefore(Instant.now().minus(Duration.ofDays(1)));
  }
}
