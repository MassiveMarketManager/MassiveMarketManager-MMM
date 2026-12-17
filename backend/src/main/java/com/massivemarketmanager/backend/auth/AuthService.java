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
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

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

  /**
   * Hash of a random password, made by the current encoder: unknown addresses go through the same
   * password check as known ones, so sign-in takes as long for both. Generated at startup so it
   * always matches the encoder's algorithm and cost.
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
   *   <li>new address: account created as pending, verification mail;</li>
   *   <li>pending account: the registration restarts with this password and a new link; earlier
   *       links stop working. Nobody can hold someone else's address by registering it first.</li>
   *   <li>active account: notice to the owner, nothing changes;</li>
   *   <li>blocked or deleted account: nothing happens.</li>
   * </ul>
   */
  @Transactional
  public void register(@Valid SignUpRequestDto request) {
    final String email = normalizeEmail(request.email());
    final String passwordHash = passwordEncoder.encode(request.password() == null ? "" : request.password());

    var existing = userRepository.findByEmail(email);
    if (existing.isEmpty()) {
      var user = userMapper.toEntity(new UserRequestDto(email, passwordHash));
      // Flush now: a concurrent sign-up for the same address fails here, inside this method.
      userRepository.saveAndFlush(user);
      events.publishEvent(new VerificationMailRequested(email, verificationService.issueToken(user)));
      return;
    }

    var user = existing.get();
    switch (user.getAccountStatus()) {
      case PENDING -> {
        user.setPasswordHash(passwordHash);
        events.publishEvent(new VerificationMailRequested(email, verificationService.issueToken(user)));
      }
      case ACTIVE -> events.publishEvent(new SignUpAttemptOnExistingAccount(email));
      case BLOCKED, DELETED -> { /* nothing, and nothing visible */ }
    }
  }

  public void resendVerification(@NotBlank String email) { /* TODO: implement this method */ }

  public AuthResponseDto signIn(@Valid SignInRequestDto request) throws AuthException {
    final String email = normalizeEmail(request.email());
    final String rawPassword = request.password() == null ? "" : request.password();

    // The password is checked first, against a dummy hash for unknown addresses: the account
    // status is revealed only to someone who knows the password.
    var userOpt = userRepository.findByEmail(email);
    boolean passwordMatches = passwordEncoder.matches(rawPassword,
        userOpt.map(User::getPasswordHash).orElse(dummyHash));
    if (userOpt.isEmpty() || !passwordMatches) {
      throw new AuthException("INVALID_CREDENTIALS");
    }

    var user = userOpt.get();

    if (user.getAccountStatus() == BLOCKED)     throw new AuthException("ACCOUNT_BLOCKED");
    // TODO: add processing logic if profile is safe-deleted
    if (user.getAccountStatus() == DELETED)     throw new AuthException("ACCOUNT_DELETED");
    if (user.getAccountStatus() == PENDING)     throw new AuthException("ACCOUNT_NOT_VERIFIED");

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
