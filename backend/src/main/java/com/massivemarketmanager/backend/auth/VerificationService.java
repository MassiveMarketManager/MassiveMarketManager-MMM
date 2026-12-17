package com.massivemarketmanager.backend.auth;

import com.massivemarketmanager.backend.user.User;
import jakarta.security.auth.message.AuthException;
import jakarta.transaction.Transactional;
import lombok.RequiredArgsConstructor;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;

import static com.massivemarketmanager.backend.user.AccountStatus.ACTIVE;
import static com.massivemarketmanager.backend.user.AccountStatus.PENDING;

@Service
@RequiredArgsConstructor
public class VerificationService {
  static final Duration TOKEN_LIFETIME = Duration.ofMinutes(15);

  private final EmailVerificationTokenRepository repo;
  private final PasswordEncoder passwordEncoder;

  /**
   * Replaces every earlier token of the user with a new one and returns it. Only its SHA-256 is
   * stored, so a database leak does not expose usable links
   */
  public String issueToken(User user) {
    repo.cleanupForUser(user, Instant.now());
    String token = SecureTokens.generate();
    var t = new EmailVerificationToken();
    t.setTokenHash(SecureTokens.sha256Hex(token));
    t.setUser(user);
    t.setExpiresAt(Instant.now().plus(TOKEN_LIFETIME));
    repo.save(t);
    return token;
  }

  /**
   * Activates the account only when the caller has both the token from the e-mail and the
   * password of the sign-up that issued it. The mail alone is not enough: otherwise anyone could
   * register someone else's address with their own password and wait for the owner to click the
   * link (pre-registration account takeover).
   */
  @Transactional
  public void verify(String token, String rawPassword) throws AuthException {
    var t = repo.findByTokenHash(SecureTokens.sha256Hex(token))
        .orElseThrow(() -> new AuthException("INVALID_TOKEN"));
    if (t.isUsed() || t.getExpiresAt().isBefore(Instant.now())) throw new AuthException("TOKEN_EXPIRED");
    var u = t.getUser();
    // Only a pending account is activated: a still valid link must not lift a block or undo a deletion.
    if (u.getAccountStatus() != PENDING
        || !passwordEncoder.matches(rawPassword == null ? "" : rawPassword, u.getPasswordHash())) {
      throw new AuthException("INVALID_TOKEN_OR_PASSWORD");
    }
    u.setAccountStatus(ACTIVE);
    t.setUsed(true);
    t.setUsedAt(Instant.now());
    // сохранение сделает JPA в транзакции
  }
}
