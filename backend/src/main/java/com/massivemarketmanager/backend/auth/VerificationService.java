package com.massivemarketmanager.backend.auth;

import com.massivemarketmanager.backend.user.EmailAddresses;
import com.massivemarketmanager.backend.user.User;
import com.massivemarketmanager.backend.user.UserRepository;
import jakarta.security.auth.message.AuthException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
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
 *
 * <p>Invariant: a new link is refused only while the address already has a live one (unexpired,
 * unused, below the limit of wrong addresses, delivered or still being delivered; a mail given up
 * on voids its link). So nobody can lock an address out: every live link
 * is in the owner's inbox and works for the owner, and as soon as none is live, the next sign-up
 * sends one. Mail per address is bounded by {@link #MAX_LIVE_LINKS} per {@link #TOKEN_LIFETIME}
 * (at most 6 a day).
 *
 * <p>Invitations (#244, {@link InvitationService}) are links of their own purpose and are confirmed
 * here in the same way. While public sign-up is closed, only they work.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class VerificationService {

  /** NIST SP 800-63B-4 allows up to 24 h for codes sent by e-mail; shorter limits a leaked link. */
  static final Duration TOKEN_LIFETIME = Duration.ofHours(8);

  /** The longest time that recommendation allows: an invited person did not just ask for the mail. */
  static final Duration INVITATION_LIFETIME = Duration.ofHours(24);

  /** Live links per address, sign-up links and invitations counted separately. */
  static final int MAX_LIVE_LINKS = 2;

  /** Wrong e-mail addresses entered with one link before it stops working. */
  static final int MAX_FAILED_CHECKS = 5;

  /**
   * Passwords per link that are looked up in the breach database. Passwords refused by the local
   * list are not counted: they cause no outgoing request.
   */
  static final int MAX_PASSWORD_LOOKUPS = 10;

  /**
   * Tokens are kept this long after creation, so the page can say why a link no longer works, then
   * deleted. An invitation can work until two days after its creation: up to one in the outbox, then
   * one from sending. Not longer than {@link #UNCONFIRMED_RETENTION}, which would be delayed by it.
   */
  static final Duration RETENTION = Duration.ofDays(3);

  /**
   * An account that is not confirmed is deleted this long after its first sign-up, but never while
   * it has a link (kept for {@link #RETENTION}). Its owner may not even know about it: anybody can
   * enter any address. Signing up again later simply starts over.
   */
  static final Duration UNCONFIRMED_RETENTION = Duration.ofDays(3);

  /** Accounts looked at in one run; the rest follows an hour later. */
  static final int UNCONFIRMED_BATCH = 500;

  private final EmailVerificationTokenRepository repo;
  private final UserRepository users;
  private final TokenService sessions;
  private final PasswordBlocklist blocklist;
  private final PwnedPasswords pwnedPasswords;
  private final PasswordEncoder passwordEncoder;
  private final TransactionOperations transactions;
  private final AuthMailOutbox mails;
  private final PublicSignUp publicSignUp;
  private final Clock clock;

  private final ThrottledWarning limitReached =
      new ThrottledWarning(log, "Sign-up link limit reached: no new link while one is live");

  /**
   * Records a sign-up link and queues its mail, unless the address already has
   * {@link #MAX_LIVE_LINKS} live links. Runs in the caller's transaction, which holds the lock on
   * the user row. The token itself is generated only when the mail is sent; until then the row
   * holds the digest of a random value nobody knows.
   *
   * @return whether a link was created
   */
  public boolean issueLink(User user) {
    Instant now = clock.instant();
    if (countLive(user, now) >= MAX_LIVE_LINKS) {
      limitReached.occurred("user id " + user.getId());
      return false;
    }
    var t = newLink(user, TokenPurpose.SIGN_UP, now);
    repo.save(t);
    mails.signUpLink(t);
    return true;
  }

  /** A link whose token nobody knows yet: it is generated when the mail is sent (AuthMailWorker). */
  static EmailVerificationToken newLink(User user, TokenPurpose purpose, Instant now) {
    var t = new EmailVerificationToken();
    t.setTokenHash(SecureTokens.sha256Hex(SecureTokens.generate()));
    t.setPurpose(purpose);
    t.setUser(user);
    t.setCreatedAt(now);
    t.setExpiresAt(now.plus(lifetime(purpose)));
    return t;
  }

  /** How long a link works, from queueing and again from sending. The mails name the same times. */
  static Duration lifetime(TokenPurpose purpose) {
    return switch (purpose) {
      case SIGN_UP -> TOKEN_LIFETIME;
      case INVITATION -> INVITATION_LIFETIME;
      case PASSWORD_RESET -> throw new IllegalArgumentException("not decided yet (#220)");
    };
  }

  /** Live = usable: the same conditions as {@link #problemWith}, so a dead link holds no slot. */
  long countLive(User user, Instant now) {
    return repo.countLive(user, TokenPurpose.SIGN_UP, now, MAX_FAILED_CHECKS, MAX_PASSWORD_LOOKUPS);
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
   * <ol>
   *   <li>The password policy is checked by request validation before this runs.</li>
   *   <li>The token is looked up (a cheap read): nobody can make the server hash passwords
   *       without a valid link.</li>
   *   <li>The e-mail address is compared in a short transaction under the user-row lock, so
   *       concurrent guesses are counted one by one and the limit of {@link #MAX_FAILED_CHECKS}
   *       wrong addresses holds. A leaked link alone (synced history, screenshot) is not enough.</li>
   *   <li>A password that is known from breaches or easy to guess is refused; the link stays
   *       usable. The local list decides first. The breach database is asked in addition, only for
   *       the holder of a link and at most {@link #MAX_PASSWORD_LOOKUPS} times per link.</li>
   *   <li>The password is hashed outside any transaction, before the breach database is asked: a
   *       busy server must not use up one of the lookups.</li>
   *   <li>A transaction locks the user row and checks everything again, so two submissions or two
   *       links cannot both succeed. It sets the password, activates the account, voids the other
   *       links, ends any sessions and queues the "account activated" mail.</li>
   * </ol>
   *
   * @return the account that is active now
   */
  public User verify(String token, String email, String rawPassword) throws AuthException {
    var t = usableToken(token);
    Long tokenId = t.getId();
    Long userId = t.getUser().getId();
    String address = EmailAddresses.normalize(email);

    AuthException addressProblem = transactions.execute(status -> {
      var user = users.findByIdForUpdate(userId).orElseThrow();
      var fresh = repo.findById(tokenId).orElse(null);
      AuthException problem = problemWith(fresh, user, clock.instant());
      if (problem != null) {
        return problem;
      }
      if (hasNoLookupsLeft(fresh)) {
        return new AuthException("INVALID_LINK");
      }
      if (!address.equals(user.getEmail())) {
        fresh.setFailedChecks(fresh.getFailedChecks() + 1); // committed: this method returns, not throws
        return new AuthException("INVALID_LINK_OR_EMAIL");
      }
      return null;
    });
    if (addressProblem != null) {
      throw new AccountAuthException(addressProblem.getMessage(), userId);
    }

    if (blocklist.contains(rawPassword, address)) {
      throw new AccountAuthException("PASSWORD_COMPROMISED", userId);
    }
    // Hashed before the lookup is counted: if the server is too busy (503) the attempt costs nothing.
    String passwordHash = passwordEncoder.encode(rawPassword);

    // Counted before asking, so parallel requests cannot exceed the limit. Under the user-row lock
    // like every other change of the link: writing the entity elsewhere would restore an old count.
    boolean mayAsk = Boolean.TRUE.equals(transactions.execute(s -> {
      users.findByIdForUpdate(userId).orElseThrow();
      return repo.reservePasswordLookup(tokenId, MAX_PASSWORD_LOOKUPS) == 1;
    }));
    if (!mayAsk) {
      throw new AccountAuthException("INVALID_LINK", userId);
    }
    if (pwnedPasswords.contains(rawPassword)) {
      throw new AccountAuthException("PASSWORD_COMPROMISED", userId);
    }

    var confirmed = new AtomicReference<User>();
    AuthException failure = transactions.execute(status -> {
      var user = users.findByIdForUpdate(userId).orElseThrow();
      confirmed.set(user);
      var fresh = repo.findById(tokenId).orElse(null);
      AuthException problem = problemWith(fresh, user, clock.instant());
      if (problem != null) {
        return problem;
      }
      Instant now = clock.instant();
      user.setPasswordHash(passwordHash);
      user.setAccountStatus(ACTIVE);
      fresh.setUsed(true);
      fresh.setUsedAt(now);
      repo.voidOtherTokens(user, TokenPurpose.SIGN_UP, tokenId, now);
      repo.voidOtherTokens(user, TokenPurpose.INVITATION, tokenId, now);
      sessions.endAllSessions(userId); // none should exist; cheap insurance
      mails.accountActivated(user.getEmail());
      return null;
    });
    if (failure != null) {
      throw new AccountAuthException(failure.getMessage(), userId);
    }
    return confirmed.get();
  }

  private EmailVerificationToken usableToken(String token) throws AuthException {
    var t = repo.findByTokenHashWithUser(SecureTokens.sha256Hex(token == null ? "" : token)).orElse(null);
    AuthException problem = problemWith(t, t == null ? null : t.getUser(), clock.instant());
    if (problem != null) {
      throw new AccountAuthException(problem.getMessage(), t == null ? null : t.getUser().getId());
    }
    if (hasNoLookupsLeft(t)) {
      throw new AccountAuthException("INVALID_LINK", t.getUser().getId());
    }
    return t;
  }

  /** Not part of {@link #problemWith}: the last lookup may still lead to a confirmed account. */
  private static boolean hasNoLookupsLeft(EmailVerificationToken t) {
    return t.getPasswordLookups() >= MAX_PASSWORD_LOOKUPS;
  }

  /**
   * Why a sign-up link or an invitation cannot be used now, or null. Codes only for the holder of the
   * link. A revoked invitation is an INVALID_LINK until the account is confirmed through a later one;
   * then, like every void link of an active account, it says ALREADY_CONFIRMED.
   */
  private AuthException problemWith(EmailVerificationToken t, User user, Instant now) {
    if (t == null || !(t.getPurpose() == TokenPurpose.SIGN_UP || t.getPurpose() == TokenPurpose.INVITATION)
        || t.getFailedChecks() >= MAX_FAILED_CHECKS) {
      return new AuthException("INVALID_LINK");
    }
    if (user.getAccountStatus() == ACTIVE && t.isUsed()) {
      return new AuthException("ALREADY_CONFIRMED"); // "sign in instead"
    }
    if (t.isUsed() || user.getAccountStatus() != PENDING || !publicSignUp.accepts(t.getPurpose())) {
      return new AuthException("INVALID_LINK");
    }
    if (t.getExpiresAt().isBefore(now)) {
      return new AuthException("LINK_EXPIRED");
    }
    return null;
  }

  @Scheduled(fixedDelayString = "PT1H", initialDelayString = "PT5M")
  @Transactional
  public void deleteOldTokens() {
    repo.deleteCreatedBefore(clock.instant().minus(RETENTION));
  }

  /**
   * Separate from {@link #deleteOldTokens}, so a failure of one does not stop the other. One short
   * transaction per account: an account that cannot be deleted (other data refers to it, which
   * should not happen) is reported and does not keep the others from being deleted.
   */
  @Scheduled(fixedDelayString = "PT1H", initialDelayString = "PT6M")
  public void deleteUnconfirmedAccounts() {
    // The same time zone as UserEntityListener, which writes created_at.
    var before = LocalDateTime.ofInstant(clock.instant().minus(UNCONFIRMED_RETENTION), ZoneId.systemDefault());
    int deleted = 0;
    var last = new AtomicLong();
    for (int i = 0; i < UNCONFIRMED_BATCH; i++) {
      long after = last.get();
      try {
        deleted += transactions.execute(status -> users.lockNextUnconfirmed(after, before).map(id -> {
          last.set(id);
          return users.deleteWithoutLinks(id);
        }).orElse(0));
      } catch (DataIntegrityViolationException e) {
        log.error("Unconfirmed account {} was not deleted: other data refers to it", last.get());
      }
      if (last.get() == after) {
        break; // none left
      }
    }
    if (deleted > 0) {
      log.info("Deleted {} accounts that were never confirmed", deleted);
    }
  }
}
