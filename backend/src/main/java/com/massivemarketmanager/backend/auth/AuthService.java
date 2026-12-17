package com.massivemarketmanager.backend.auth;

import com.massivemarketmanager.backend.auth.AuthMailEvents.SignUpAttemptOnExistingAccount;
import com.massivemarketmanager.backend.auth.AuthMailEvents.VerificationMailRequested;
import com.massivemarketmanager.backend.user.*;
import jakarta.annotation.PostConstruct;
import jakarta.security.auth.message.AuthException;
import jakarta.transaction.Transactional;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionOperations;

import java.time.Duration;
import java.time.Instant;
import java.util.Locale;

import static com.massivemarketmanager.backend.user.AccountStatus.*;

@Service
@RequiredArgsConstructor
public class AuthService {

  private final UserRepository userRepository;
  private final UserMapper userMapper;
  private final PasswordEncoder passwordEncoder;
  private final TokenService tokenService;
  private final VerificationService verificationService;

  private final ApplicationEventPublisher events;
  private final TransactionOperations transactions;

  /**
   * Hash of a random password, made by the current encoder. Unknown addresses are checked against
   * it, so sign-in takes as long for them as for known ones; pending accounts store it as their
   * password, so they can never be signed in to (their real password waits in the sign-up attempt
   * until it is verified). Generated at startup so it always matches the encoder's algorithm and cost.
   */
  private String dummyHash;

  @PostConstruct
  void initDummyHash() {
    dummyHash = passwordEncoder.encode(SecureTokens.generate());
  }

  /**
   * Same outcome for every address, so sign-up does not reveal which addresses have an account:
   * the caller always gets the same response, and the password is always hashed. Mails are sent
   * after commit and asynchronously, so their cost is not visible either.
   * <ul>
   *   <li>new address: pending account and a sign-up attempt with this password, verification mail;</li>
   *   <li>pending account: one more attempt with its own password and link, unless the address
   *       already has {@link VerificationService#MAX_LIVE_ATTEMPTS} live ones. Earlier attempts
   *       stay valid: nobody can replace another person's password or invalidate their link.</li>
   *   <li>active account: notice to the owner, nothing changes;</li>
   *   <li>blocked or deleted account: nothing happens.</li>
   * </ul>
   * The password is hashed before the transaction starts, so no database connection is held
   * during the expensive hash.
   */
  public void register(@Valid SignUpRequestDto request) {
    final String email = normalizeEmail(request.email());
    final String passwordHash = passwordEncoder.encode(request.password() == null ? "" : request.password());
    try {
      transactions.executeWithoutResult(status -> registerInTransaction(email, passwordHash));
    } catch (DataIntegrityViolationException e) {
      if (!isDuplicateEmail(e)) {
        throw e;
      }
      // A concurrent sign-up for the same address won the race: the address exists now, which is
      // the "existing address" case. Rolled back, so no mail is sent for this attempt.
    }
  }

  private void registerInTransaction(String email, String passwordHash) {
    var existing = userRepository.findByEmail(email);
    if (existing.isEmpty()) {
      var user = userMapper.toEntity(new UserRequestDto(email, dummyHash));
      // Flush now: a concurrent sign-up for the same address fails here, inside the transaction.
      userRepository.saveAndFlush(user);
      verificationService.issueToken(user, passwordHash)
          .ifPresent(token -> events.publishEvent(new VerificationMailRequested(email, token)));
      return;
    }

    var user = existing.get();
    switch (user.getAccountStatus()) {
      case PENDING -> verificationService.issueToken(user, passwordHash)
          .ifPresent(token -> events.publishEvent(new VerificationMailRequested(email, token)));
      case ACTIVE -> events.publishEvent(new SignUpAttemptOnExistingAccount(email));
      case BLOCKED, DELETED -> { /* nothing, and nothing visible */ }
    }
  }

  /** Only the unique constraint on users.email is the expected race; anything else is a bug. */
  private static boolean isDuplicateEmail(DataIntegrityViolationException e) {
    for (Throwable t = e; t != null; t = t.getCause()) {
      if (t instanceof org.hibernate.exception.ConstraintViolationException cve) {
        return cve.getConstraintName() != null
            && cve.getConstraintName().toLowerCase(Locale.ROOT).contains("ux_users_email");
      }
    }
    return false;
  }

  public void resendVerification(@NotBlank String email) { /* TODO: implement this method */ }

  public AuthResponseDto signIn(@Valid SignInRequestDto request) throws AuthException {
    final String email = normalizeEmail(request.email());
    final String rawPassword = request.password() == null ? "" : request.password();

    // The password is checked first, against a dummy hash for unknown addresses. A pending account
    // answers like a wrong password even with the right one: anyone can sign up an address with a
    // password of their choice, so "not verified" would tell them the address had no account.
    // Blocked and deleted accounts may say so: only their owner knows their password.
    var userOpt = userRepository.findByEmail(email);
    boolean passwordMatches = passwordEncoder.matches(rawPassword,
        userOpt.map(User::getPasswordHash).orElse(dummyHash));
    if (userOpt.isEmpty() || !passwordMatches || userOpt.get().getAccountStatus() == PENDING) {
      throw new AuthException("INVALID_CREDENTIALS");
    }

    var user = userOpt.get();

    if (user.getAccountStatus() == BLOCKED)     throw new AuthException("ACCOUNT_BLOCKED");
    // TODO: add processing logic if profile is safe-deleted
    if (user.getAccountStatus() == DELETED)     throw new AuthException("ACCOUNT_DELETED");

    if (passwordEncoder.upgradeEncoding(user.getPasswordHash())) {
      user.setPasswordHash(passwordEncoder.encode(rawPassword));
      userRepository.save(user);
    }

    return issueTokens(user);
  }

  /**
   * Exchanges a refresh token for a fresh access token, rotating the refresh
   * token in the process. Reachable without a valid access token by design —
   * the whole point is that the access token has already expired.
   */
  @Transactional
  public AuthResponseDto refresh(@NotBlank String refreshToken) throws AuthException {
    var stored = tokenService.resolveRefreshToken(refreshToken)
        .orElseThrow(() -> new AuthException("INVALID_REFRESH_TOKEN"));

    var user = stored.getUser();

    // A token issued before the account was blocked/deleted must stop working.
    if (user.getAccountStatus() == BLOCKED)     throw new AuthException("ACCOUNT_BLOCKED");
    if (user.getAccountStatus() == DELETED)     throw new AuthException("ACCOUNT_DELETED");
    if (user.getAccountStatus() == PENDING)     throw new AuthException("ACCOUNT_NOT_VERIFIED");

    return issueTokens(user);
  }

  /**
   * Revokes the user's refresh tokens. Deliberately silent when the token is
   * unknown or already revoked, so signing out twice is not an error.
   */
  @Transactional
  public void logout(String refreshToken) {
    tokenService.resolveRefreshToken(refreshToken)
        .ifPresent(rt -> tokenService.revokeAllRefreshTokens(rt.getUser().getId()));
  }

  private AuthResponseDto issueTokens(User user) {
    var access = tokenService.createAccessToken(user);   // -> { token(), expiresAt() }
    var refresh = tokenService.rotateRefreshToken(user); // -> { token() }

    return new AuthResponseDto(
        access.token(),
        refresh.token(),
        "Bearer",
        Math.max(0, Duration.between(Instant.now(), access.expiresAt()).getSeconds()),
        userMapper.toSummaryDto(user)
    );
  }

  private static String normalizeEmail(String email) {
    return email == null ? "" : email.trim().toLowerCase(Locale.ROOT);
  }
}
