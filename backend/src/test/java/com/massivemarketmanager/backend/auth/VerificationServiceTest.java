package com.massivemarketmanager.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.massivemarketmanager.backend.user.AccountStatus;
import com.massivemarketmanager.backend.user.User;
import jakarta.security.auth.message.AuthException;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

class VerificationServiceTest {

  private static final PasswordEncoder ENCODER = new BCryptPasswordEncoder(4); // fast for tests
  private static final String PASSWORD = "the password of this sign-up attempt";
  private static final String UNUSABLE = "hash nobody can match";

  private final EmailVerificationTokenRepository repo = mock(EmailVerificationTokenRepository.class);
  private final VerificationService service = new VerificationService(repo, ENCODER);

  /** A user with the given status and a stored attempt "t" made with PASSWORD. */
  private EmailVerificationToken attempt(AccountStatus status, Instant expiresAt, boolean used) {
    var user = User.builder().id(1L).email("alice@example.com").passwordHash(UNUSABLE).build();
    user.setAccountStatus(status);
    var token = new EmailVerificationToken();
    token.setId(10L);
    token.setTokenHash(SecureTokens.sha256Hex("t"));
    token.setPasswordHash(ENCODER.encode(PASSWORD));
    token.setUser(user);
    token.setExpiresAt(expiresAt);
    token.setUsed(used);
    when(repo.findByTokenHash(SecureTokens.sha256Hex("t"))).thenReturn(Optional.of(token));
    return token;
  }

  @Test
  void activatesWithTheAttemptsPasswordOnceAndVoidsOtherAttempts() throws AuthException {
    var token = attempt(AccountStatus.PENDING, Instant.now().plusSeconds(60), false);
    var user = token.getUser();

    service.verify("t", PASSWORD);

    assertThat(user.getAccountStatus()).isEqualTo(AccountStatus.ACTIVE);
    assertThat(user.getPasswordHash()).isEqualTo(token.getPasswordHash());
    assertThat(ENCODER.matches(PASSWORD, user.getPasswordHash())).isTrue();
    verify(repo).deleteOtherAttempts(user, 10L);
    assertThatThrownBy(() -> service.verify("t", PASSWORD)).isInstanceOf(AuthException.class);
  }

  /**
   * Pre-registration takeover: the attacker signed up the victim's address with the attacker's
   * password; the victim has the mail and clicks the link. Without the attacker's password the
   * account must not become active.
   */
  @Test
  void theLinkAloneDoesNotActivateAnAccount() {
    var user = attempt(AccountStatus.PENDING, Instant.now().plusSeconds(60), false).getUser();

    assertThatThrownBy(() -> service.verify("t", "the victim's own password"))
        .isInstanceOf(AuthException.class)
        .hasMessage("INVALID_TOKEN_OR_PASSWORD");
    assertThatThrownBy(() -> service.verify("t", null)).isInstanceOf(AuthException.class);
    assertThat(user.getAccountStatus()).isEqualTo(AccountStatus.PENDING);
    assertThat(user.getPasswordHash()).isEqualTo(UNUSABLE);
    verify(repo, never()).deleteOtherAttempts(any(), any());
  }

  @ParameterizedTest
  @EnumSource(value = AccountStatus.class, names = {"BLOCKED", "DELETED", "ACTIVE"})
  void doesNotChangeAnAccountThatIsNotPending(AccountStatus status) {
    var user = attempt(status, Instant.now().plusSeconds(60), false).getUser();

    assertThatThrownBy(() -> service.verify("t", PASSWORD))
        .isInstanceOf(AuthException.class)
        .hasMessage("INVALID_TOKEN_OR_PASSWORD");
    assertThat(user.getAccountStatus()).isEqualTo(status);
    assertThat(user.getPasswordHash()).isEqualTo(UNUSABLE);
  }

  @Test
  void rejectsExpiredAndUnknownTokens() {
    var user = attempt(AccountStatus.PENDING, Instant.now().minusSeconds(1), false).getUser();

    assertThatThrownBy(() -> service.verify("t", PASSWORD)).isInstanceOf(AuthException.class);
    assertThatThrownBy(() -> service.verify("unknown", PASSWORD)).isInstanceOf(AuthException.class);
    assertThat(user.getAccountStatus()).isEqualTo(AccountStatus.PENDING);
  }

  @Test
  void issuedTokenIsRandomAndOnlyItsDigestAndTheAttemptsHashAreStored() {
    var user = User.builder().id(1L).email("alice@example.com").passwordHash(UNUSABLE).build();
    var saved = ArgumentCaptor.forClass(EmailVerificationToken.class);

    String first = service.issueToken(user, "hash-1").orElseThrow();
    String second = service.issueToken(user, "hash-2").orElseThrow();

    verify(repo, org.mockito.Mockito.times(2)).save(saved.capture());
    assertThat(first).hasSize(43).isNotEqualTo(second);
    var stored = saved.getAllValues().get(0);
    assertThat(stored.getTokenHash()).isEqualTo(SecureTokens.sha256Hex(first)).isNotEqualTo(first);
    assertThat(stored.getPasswordHash()).isEqualTo("hash-1");
    assertThat(saved.getAllValues().get(1).getPasswordHash()).isEqualTo("hash-2");
    assertThat(user.getPasswordHash()).isEqualTo(UNUSABLE); // attempts never touch the account
  }

  /** Beyond the cap no attempt is created, and none of the existing ones is evicted. */
  @Test
  @ExtendWith(OutputCaptureExtension.class)
  void noNewAttemptWhenTheAddressHasTheMaximumOfLiveAttempts(CapturedOutput output) {
    var user = User.builder().id(1L).email("alice@example.com").passwordHash(UNUSABLE).build();
    when(repo.countLive(eq(user), any())).thenReturn((long) VerificationService.MAX_LIVE_ATTEMPTS);

    assertThat(service.issueToken(user, "hash")).isEmpty();
    verify(repo, never()).save(any());
    verify(repo, never()).deleteOtherAttempts(any(), any());
    // Logged for lockout detection: the user id, never the address.
    assertThat(output.getAll())
        .contains("Sign-up attempt limit reached for user id 1")
        .doesNotContain("alice@example.com");
  }
}
