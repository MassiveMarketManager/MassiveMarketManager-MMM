package com.massivemarketmanager.backend.auth;

import com.massivemarketmanager.backend.user.User;
import jakarta.security.auth.message.AuthException;
import jakarta.transaction.Transactional;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import static com.massivemarketmanager.backend.user.AccountStatus.ACTIVE;
import static com.massivemarketmanager.backend.user.AccountStatus.PENDING;

@Service
@RequiredArgsConstructor
public class VerificationService {
  static final Duration TOKEN_LIFETIME = Duration.ofMinutes(15);

  /**
   * Live sign-up attempts per address. Beyond this no new attempt is created (the caller still
   * gets the same answer). Existing attempts are never evicted: an attacker who keeps signing up
   * someone else's address cannot invalidate the owner's link, only delay a new one until the
   * attacker's own attempts expire.
   */
  static final int MAX_LIVE_ATTEMPTS = 3;

  private final EmailVerificationTokenRepository repo;
  private final PasswordEncoder passwordEncoder;

  /**
   * Records a sign-up attempt with its own password hash and returns the token for the mail, or
   * empty when the address already has {@link #MAX_LIVE_ATTEMPTS} live attempts. Only the token's
   * SHA-256 is stored, so a database leak does not expose usable links. Runs inside the caller's
   * transaction.
   */
  public Optional<String> issueToken(User user, String passwordHash) {
    Instant now = Instant.now();
    if (repo.countLive(user, now) >= MAX_LIVE_ATTEMPTS) {
      return Optional.empty();
    }
    String token = SecureTokens.generate();
    var t = new EmailVerificationToken();
    t.setTokenHash(SecureTokens.sha256Hex(token));
    t.setPasswordHash(passwordHash);
    t.setUser(user);
    t.setExpiresAt(now.plus(TOKEN_LIFETIME));
    repo.save(t);
    return Optional.of(token);
  }

  /**
   * Activates the account only when the caller has both the token from the e-mail and the
   * password of the sign-up attempt that issued it. The mail alone is not enough: otherwise anyone
   * could register someone else's address with their own password and wait for the owner to click
   * the link (pre-registration account takeover). The attempt's password becomes the account's
   * password; all other attempts are deleted.
   */
  @Transactional
  public void verify(String token, String rawPassword) throws AuthException {
    var t = repo.findByTokenHash(SecureTokens.sha256Hex(token))
        .orElseThrow(() -> new AuthException("INVALID_TOKEN"));
    if (t.isUsed() || t.getExpiresAt().isBefore(Instant.now())) throw new AuthException("TOKEN_EXPIRED");
    var u = t.getUser();
    // Only a pending account is activated: a still valid link must not lift a block or undo a deletion.
    if (u.getAccountStatus() != PENDING
        || !passwordEncoder.matches(rawPassword == null ? "" : rawPassword, t.getPasswordHash())) {
      throw new AuthException("INVALID_TOKEN_OR_PASSWORD");
    }
    u.setPasswordHash(t.getPasswordHash());
    u.setAccountStatus(ACTIVE);
    t.setUsed(true);
    t.setUsedAt(Instant.now());
    repo.deleteOtherAttempts(u, t.getId());
  }

  /** Expired tokens are removed here, not on every sign-up (that would scan and lock the table). */
  @Scheduled(fixedDelayString = "PT1H", initialDelayString = "PT5M")
  @Transactional
  public void deleteExpiredTokens() {
    repo.deleteExpired(Instant.now());
  }
}
