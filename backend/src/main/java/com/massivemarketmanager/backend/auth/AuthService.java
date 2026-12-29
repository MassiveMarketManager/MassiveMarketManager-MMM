package com.massivemarketmanager.backend.auth;

import com.massivemarketmanager.backend.limits.ClientAddress;
import com.massivemarketmanager.backend.limits.KnownDevices;
import com.massivemarketmanager.backend.limits.SignInGuard;
import com.massivemarketmanager.backend.user.*;
import jakarta.annotation.PostConstruct;
import jakarta.security.auth.message.AuthException;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.ResponseCookie;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionOperations;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static com.massivemarketmanager.backend.user.AccountStatus.*;

@Service
@RequiredArgsConstructor
public class AuthService {

  private final UserRepository userRepository;
  private final UserMapper userMapper;
  private final PasswordEncoder passwordEncoder;
  private final TokenService tokenService;
  private final VerificationService verificationService;
  private final SignInGuard signInGuard;
  private final KnownDevices knownDevices;

  private final AuthMailOutbox mails;
  private final TransactionOperations transactions;
  private final Clock clock;

  /** At most one "someone tried to sign up with your address" notice per account in this period. */
  static final Duration NOTICE_INTERVAL = Duration.ofDays(1);

  /**
   * Hash of a random value, made by the current encoder at startup, kept in memory only. Sign-in
   * checks unknown and pending addresses against it, so they take as long as a wrong password for
   * an active account. Holds only while all hashes have the same parameters: when those are
   * raised, accounts still on the old ones answer at another speed until their next sign-in. Such
   * a change needs a second dummy hash with the old parameters, checked for everyone.
   */
  private String dummyHash;

  @PostConstruct
  void initDummyHash() {
    dummyHash = passwordEncoder.encode(SecureTokens.generate());
  }

  /**
   * Sign-up only proves access to the mailbox (design D16 of #102); the password is chosen later,
   * by whoever holds a link from that mailbox (VerificationService.verify). Same outcome for every
   * address, so sign-up does not reveal which addresses have an account:
   * <ul>
   *   <li>new address: pending account without a password, sign-up link by mail;</li>
   *   <li>pending account: another link unless one is still live (VerificationService); earlier
   *       links stay valid;</li>
   *   <li>active account: notice to the owner, at most one per {@link #NOTICE_INTERVAL};</li>
   *   <li>blocked or deleted account: nothing happens.</li>
   * </ul>
   * Mails go into the outbox in the same transaction. Sign-ups of one address are serialised by a
   * lock that is tried, not waited for: if another sign-up of the address holds it, this one does
   * nothing (that one does the work). No request queues up, and a race causes no database error,
   * so the address never reaches the application or database logs.
   *
   * @return the account of the address if it was looked up or created; only for the log of security
   *     events, never for the answer
   */
  public Optional<Long> register(@Valid SignUpRequestDto request) {
    final String email = EmailAddresses.normalize(request.email());
    try {
      return Optional.ofNullable(transactions.execute(status -> registerInTransaction(email)));
    } catch (DuplicateEmail _) {
      // Only if a row for the address was created outside sign-up meanwhile. Rolled back, nothing
      // is sent for this request.
      return Optional.empty();
    }
  }

  private Long registerInTransaction(String email) {
    if (!userRepository.tryLockSignUp(email)) {
      return null; // another sign-up of this address is running
    }
    // Waits only for a short confirmation transaction holding the row (VerificationService).
    var existing = userRepository.findByEmailForUpdate(email);
    if (existing.isEmpty()) {
      var user = userMapper.toEntity(new UserRequestDto(email, null));
      try {
        // Flush now, so a collision (a row created outside sign-up) fails inside the transaction.
        userRepository.saveAndFlush(user);
      } catch (DataIntegrityViolationException e) {
        // A fresh row can only collide on the e-mail address (no other unique value is set). The
        // check uses the standard SQLState, not the text of the database message, which depends
        // on the server's language.
        if (isUniqueViolation(e)) {
          throw new DuplicateEmail();
        }
        throw e;
      }
      verificationService.issueLink(user);
      return user.getId();
    }

    var user = existing.get();
    switch (user.getAccountStatus()) {
      case PENDING -> verificationService.issueLink(user);
      case ACTIVE -> {
        Instant now = clock.instant();
        Instant last = user.getLastSignUpNoticeAt();
        if (last == null || !last.plus(NOTICE_INTERVAL).isAfter(now)) {
          user.setLastSignUpNoticeAt(now);
          mails.signUpNotice(email);
        }
      }
      case BLOCKED, DELETED -> { /* nothing, and nothing visible */ }
    }
    return user.getId();
  }

  /** SQLState 23505: unique_violation (PostgreSQL and the SQL standard). */
  private static boolean isUniqueViolation(Throwable e) {
    for (Throwable t = e; t != null; t = t.getCause()) {
      if (t instanceof java.sql.SQLException sql && "23505".equals(sql.getSQLState())) {
        return true;
      }
    }
    return false;
  }

  /** Lost race on users.email during sign-up; rolls the transaction back. */
  private static final class DuplicateEmail extends RuntimeException {
    DuplicateEmail() {
      super(null, null, false, false);
    }
  }

  /**
   * @param session the {@link SessionCookies}
   * @param device  the new {@link KnownDevices} cookie
   */
  public record SignIn(AuthResponseDto tokens, List<ResponseCookie> session, ResponseCookie device, long userId,
      long sessionId) {
    @Override
    public String toString() {
      return "SignIn[<redacted>]";
    }
  }

  /** @param session the {@link SessionCookies} */
  public record Refresh(AuthResponseDto tokens, List<ResponseCookie> session) {
    @Override
    public String toString() {
      return "Refresh[<redacted>]";
    }
  }

  /**
   * @param client see {@link ClientAddress}
   * @param device genuine {@link KnownDevices} cookie whose limit has paid for this request, or null
   */
  public SignIn signIn(@Valid SignInRequestDto request, String client, KnownDevices.Device device) throws AuthException {
    final String email = EmailAddresses.normalize(request.email());
    final String rawPassword = request.password() == null ? "" : request.password();

    // The password is checked first. Unknown and pending addresses (a pending account has no
    // password yet) are checked against the in-memory dummy hash, so they cost the same as a wrong
    // password and answer the same. Blocked and deleted accounts may say so after the right
    // password: only their owner knows it.
    //
    // The attempt is counted first, before the database is asked: a refusal is not hidden behind the
    // time of a hash, so it must not take longer for addresses that exist. Only a device that signed
    // in with this very address before goes the other way round.
    boolean ownDevice = knownDevices.isFor(device, email);
    var attempt = ownDevice ? null : signInGuard.start(client, email, device == null);
    var userOpt = userRepository.findByEmail(email);
    if (ownDevice) {
      attempt = userOpt.filter(u -> knownDevices.isCurrent(device, u)).isPresent()
          ? signInGuard.startKnown(device, client, email)
          : signInGuard.start(client, email, false); // the password has changed since
    }
    String hashToCheck = userOpt
        .filter(u -> u.getAccountStatus() != PENDING && u.getPasswordHash() != null)
        .map(User::getPasswordHash)
        .orElse(dummyHash);
    boolean passwordMatches;
    try {
      passwordMatches = passwordEncoder.matches(rawPassword, hashToCheck);
    } catch (PasswordHashingBusyException e) {
      attempt.undo();
      throw e;
    }
    if (!passwordMatches || hashToCheck == dummyHash) {
      throw new AccountAuthException("INVALID_CREDENTIALS", userOpt.map(User::getId).orElse(null));
    }

    var user = userOpt.get();
    attempt.succeeded(user.getId());

    if (user.getAccountStatus() == BLOCKED)     throw new AccountAuthException("ACCOUNT_BLOCKED", user.getId());
    // TODO: add processing logic if profile is safe-deleted
    if (user.getAccountStatus() == DELETED)     throw new AccountAuthException("ACCOUNT_DELETED", user.getId());

    if (passwordEncoder.upgradeEncoding(user.getPasswordHash())) {
      upgradeHash(user, rawPassword);
    }

    // Empty if the account has changed since the password was checked: a new password, blocked, or
    // another sign-in has just upgraded the hash. Not a wrong password; the next try gets the exact answer.
    var tokens = tokenService.startSession(user).orElseThrow(() -> new AccountChangedException(user.getId()));
    return new SignIn(response(tokens), cookies(tokens, SecureTokens.generate()), knownDevices.cookie(user),
        user.getId(), tokens.sessionId());
  }

  /**
   * The stored hash was made with older parameters: hash the password again (sign-in is the only
   * moment it is known). Writes just this column, and only if the hash is still the one that was
   * checked, so a password changed in the meantime is not overwritten.
   */
  private void upgradeHash(User user, String rawPassword) {
    try {
      String upgraded = passwordEncoder.encode(rawPassword);
      Integer replaced = transactions.execute(status ->
          userRepository.replacePasswordHash(user.getId(), user.getPasswordHash(), upgraded));
      if (replaced != null && replaced == 1) {
        user.setPasswordHash(upgraded); // the device cookie is bound to the stored hash
      }
    } catch (PasswordHashingBusyException _) {
      // The password was right: sign in now, upgrade next time.
    }
  }

  /**
   * Exchanges a refresh token for a new access and refresh token of the same session, see
   * {@link TokenService#refresh}. Reachable without a valid access token by design: the whole point is
   * that the access token has already expired.
   *
   * @param csrfToken stays the same: another tab may be sending it at this moment
   */
  public Refresh refresh(String refreshToken, long inactiveSeconds, String csrfToken) throws AuthException {
    var tokens = tokenService.refresh(refreshToken, inactiveSeconds);
    return new Refresh(response(tokens), cookies(tokens, csrfToken));
  }

  /**
   * Ends all sessions of the user, see {@link TokenService#signOut}. Deliberately silent when there is
   * nothing to end, so signing out twice is not an error.
   *
   * @return the user if sessions were ended
   */
  public Optional<Long> logout(String refreshToken) {
    return tokenService.signOut(refreshToken);
  }

  private AuthResponseDto response(TokenService.Tokens tokens) {
    return new AuthResponseDto(
        tokens.access().token(),
        "Bearer",
        secondsUntil(tokens.access().expiresAt()),
        secondsUntil(tokens.sessionEndsAt()),
        tokens.maxInactivity().toSeconds(),
        userMapper.toSummaryDto(tokens.user())
    );
  }

  private List<ResponseCookie> cookies(TokenService.Tokens tokens, String csrfToken) {
    return SessionCookies.of(tokens.refreshToken(), csrfToken, Duration.ofSeconds(secondsUntil(tokens.sessionEndsAt())));
  }

  private long secondsUntil(Instant end) {
    return Math.max(0, Duration.between(clock.instant(), end).getSeconds());
  }

}
