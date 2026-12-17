package com.massivemarketmanager.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.massivemarketmanager.backend.user.AccountStatus;
import com.massivemarketmanager.backend.user.User;
import jakarta.security.auth.message.AuthException;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

class VerificationServiceTest {

  private static final PasswordEncoder ENCODER = new BCryptPasswordEncoder(4); // fast for tests
  private static final String PASSWORD = "the password chosen at sign-up";

  private final EmailVerificationTokenRepository repo = mock(EmailVerificationTokenRepository.class);
  private final VerificationService service = new VerificationService(repo, ENCODER);

  /** A user with the given status whose sign-up used PASSWORD, and a stored token "t". */
  private User userWithToken(AccountStatus status, Instant expiresAt, boolean used) {
    var user = User.builder().id(1L).email("alice@example.com").passwordHash(ENCODER.encode(PASSWORD)).build();
    user.setAccountStatus(status);
    var token = new EmailVerificationToken();
    token.setTokenHash(SecureTokens.sha256Hex("t"));
    token.setUser(user);
    token.setExpiresAt(expiresAt);
    token.setUsed(used);
    when(repo.findByTokenHash(SecureTokens.sha256Hex("t"))).thenReturn(Optional.of(token));
    return user;
  }

  @Test
  void activatesAPendingAccountOnceWithTokenAndPassword() throws AuthException {
    var user = userWithToken(AccountStatus.PENDING, Instant.now().plusSeconds(60), false);

    service.verify("t", PASSWORD);

    assertThat(user.getAccountStatus()).isEqualTo(AccountStatus.ACTIVE);
    assertThatThrownBy(() -> service.verify("t", PASSWORD)).isInstanceOf(AuthException.class);
  }

  /**
   * Pre-registration takeover: the attacker signed up the victim's address with the attacker's
   * password; the victim has the mail and clicks the link. Without the attacker's password the
   * account must not become active.
   */
  @Test
  void theLinkAloneDoesNotActivateAnAccount() {
    var user = userWithToken(AccountStatus.PENDING, Instant.now().plusSeconds(60), false);

    assertThatThrownBy(() -> service.verify("t", "the victim's own password"))
        .isInstanceOf(AuthException.class)
        .hasMessage("INVALID_TOKEN_OR_PASSWORD");
    assertThatThrownBy(() -> service.verify("t", null)).isInstanceOf(AuthException.class);
    assertThat(user.getAccountStatus()).isEqualTo(AccountStatus.PENDING);
  }

  @ParameterizedTest
  @EnumSource(value = AccountStatus.class, names = {"BLOCKED", "DELETED", "ACTIVE"})
  void doesNotChangeAnAccountThatIsNotPending(AccountStatus status) {
    var user = userWithToken(status, Instant.now().plusSeconds(60), false);

    assertThatThrownBy(() -> service.verify("t", PASSWORD))
        .isInstanceOf(AuthException.class)
        .hasMessage("INVALID_TOKEN_OR_PASSWORD");
    assertThat(user.getAccountStatus()).isEqualTo(status);
  }

  @Test
  void rejectsExpiredAndUnknownTokens() {
    var user = userWithToken(AccountStatus.PENDING, Instant.now().minusSeconds(1), false);

    assertThatThrownBy(() -> service.verify("t", PASSWORD)).isInstanceOf(AuthException.class);
    assertThatThrownBy(() -> service.verify("unknown", PASSWORD)).isInstanceOf(AuthException.class);
    assertThat(user.getAccountStatus()).isEqualTo(AccountStatus.PENDING);
  }

  @Test
  void issuedTokenIsRandomAndOnlyItsDigestIsStored() {
    var user = User.builder().id(1L).email("alice@example.com").passwordHash("hash").build();
    var saved = ArgumentCaptor.forClass(EmailVerificationToken.class);

    String first = service.issueToken(user);
    String second = service.issueToken(user);

    verify(repo, times(2)).save(saved.capture());
    verify(repo, times(2)).cleanupForUser(any(), any()); // earlier links die
    assertThat(first).hasSize(43).isNotEqualTo(second);
    assertThat(saved.getAllValues().getFirst().getTokenHash())
        .isEqualTo(SecureTokens.sha256Hex(first))
        .isNotEqualTo(first);
  }
}
