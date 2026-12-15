package com.massivemarketmanager.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.massivemarketmanager.backend.user.AccountStatus;
import com.massivemarketmanager.backend.user.User;
import jakarta.security.auth.message.AuthException;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class VerificationServiceTest {

  private final EmailVerificationTokenRepository repo = mock(EmailVerificationTokenRepository.class);
  private final VerificationService service = new VerificationService(repo);

  private User userWithToken(AccountStatus status, Instant expiresAt, boolean used) {
    var user = User.builder().id(1L).email("alice@example.com").passwordHash("hash").build();
    user.setAccountStatus(status);
    var token = new EmailVerificationToken();
    token.setToken("t");
    token.setUser(user);
    token.setExpiresAt(expiresAt);
    token.setUsed(used);
    when(repo.findByToken("t")).thenReturn(Optional.of(token));
    return user;
  }

  @Test
  void activatesAPendingAccountOnce() throws AuthException {
    var user = userWithToken(AccountStatus.PENDING, Instant.now().plusSeconds(60), false);

    service.verify("t");

    assertThat(user.getAccountStatus()).isEqualTo(AccountStatus.ACTIVE);
    assertThatThrownBy(() -> service.verify("t")).isInstanceOf(AuthException.class);
  }

  @ParameterizedTest
  @EnumSource(value = AccountStatus.class, names = {"BLOCKED", "DELETED", "ACTIVE"})
  void doesNotChangeAnAccountThatIsNotPending(AccountStatus status) {
    var user = userWithToken(status, Instant.now().plusSeconds(60), false);

    assertThatThrownBy(() -> service.verify("t"))
        .isInstanceOf(AuthException.class)
        .hasMessage("INVALID_TOKEN");
    assertThat(user.getAccountStatus()).isEqualTo(status);
  }

  @Test
  void rejectsExpiredAndUnknownTokens() {
    var user = userWithToken(AccountStatus.PENDING, Instant.now().minusSeconds(1), false);

    assertThatThrownBy(() -> service.verify("t")).isInstanceOf(AuthException.class);
    assertThatThrownBy(() -> service.verify("unknown")).isInstanceOf(AuthException.class);
    assertThat(user.getAccountStatus()).isEqualTo(AccountStatus.PENDING);
  }
}
