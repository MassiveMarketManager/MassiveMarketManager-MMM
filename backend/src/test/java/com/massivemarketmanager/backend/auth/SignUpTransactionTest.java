package com.massivemarketmanager.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

import com.massivemarketmanager.backend.auth.AuthMailEvents.VerificationMailRequested;
import com.massivemarketmanager.backend.config.PasswordConfig;
import com.massivemarketmanager.backend.user.AccountStatus;
import com.massivemarketmanager.backend.user.UserMapperImpl;
import com.massivemarketmanager.backend.user.UserRepository;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Sign-up against a real database and real transactions (H2): mails go out only after commit, never
 * for a rolled-back transaction, and the stored data is what the security design relies on.
 * Test methods run without a surrounding transaction, so the service's own transactions commit.
 */
@DataJpaTest
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import({AuthService.class, VerificationService.class, AuthMailListener.class, UserMapperImpl.class,
    PasswordConfig.class})
class SignUpTransactionTest {

  @Autowired AuthService authService;
  @Autowired VerificationService verificationService;
  @Autowired UserRepository users;
  @Autowired EmailVerificationTokenRepository tokens;
  @Autowired ApplicationEventPublisher events;
  @Autowired TransactionTemplate transactions;

  @MockitoBean MailService mail;
  @MockitoBean TokenService tokenService;

  @Test
  void committedSignUpSendsExactlyOneMailAndStoresOnlyDigests() throws Exception {
    String email = "tx-" + System.nanoTime() + "@example.com";
    authService.register(new SignUpRequestDto(email, "the owner's password"));

    var token = ArgumentCaptor.forClass(String.class);
    verify(mail, timeout(5_000).times(1)).sendEmailVerification(eq(email), token.capture());

    var user = users.findByEmail(email).orElseThrow();
    var stored = tokens.findByTokenHash(SecureTokens.sha256Hex(token.getValue())).orElseThrow();
    assertThat(user.getAccountStatus()).isEqualTo(AccountStatus.PENDING);
    assertThat(stored.getTokenHash()).isNotEqualTo(token.getValue());
    // The password waits in the attempt; the account itself cannot be signed in to before verification.
    assertThat(stored.getPasswordHash()).isNotEqualTo(user.getPasswordHash());
    assertThat(stored.getPasswordHash()).startsWith("$2");

    verificationService.verify(token.getValue(), "the owner's password");
    var active = users.findByEmail(email).orElseThrow();
    assertThat(active.getAccountStatus()).isEqualTo(AccountStatus.ACTIVE);
    assertThat(active.getPasswordHash()).isEqualTo(stored.getPasswordHash());
  }

  @Test
  void noMailForARolledBackTransaction() throws Exception {
    transactions.executeWithoutResult(status -> {
      events.publishEvent(new VerificationMailRequested("rolled-back@example.com", "tok"));
      status.setRollbackOnly();
    });

    verify(mail, after(1_000).never()).sendEmailVerification(anyString(), anyString());
  }

  /** Attempts do not overwrite each other: the owner's link keeps working after other sign-ups. */
  @Test
  void laterAttemptsDoNotInvalidateTheOwnersLink() throws Exception {
    String email = "owner-" + System.nanoTime() + "@example.com";
    authService.register(new SignUpRequestDto(email, "the owner's password"));
    var ownerToken = ArgumentCaptor.forClass(String.class);
    verify(mail, timeout(5_000)).sendEmailVerification(eq(email), ownerToken.capture());

    for (int i = 0; i < 5; i++) { // the attacker keeps signing the address up
      authService.register(new SignUpRequestDto(email, "the attacker's password " + i));
    }
    var user = users.findByEmail(email).orElseThrow();
    assertThat(tokens.countLive(user, Instant.now())).isEqualTo(VerificationService.MAX_LIVE_ATTEMPTS);

    verificationService.verify(ownerToken.getValue(), "the owner's password");

    assertThat(users.findByEmail(email).orElseThrow().getAccountStatus()).isEqualTo(AccountStatus.ACTIVE);
    assertThat(tokens.countLive(user, Instant.now())).isZero(); // the other attempts are gone
  }

  @Test
  void expiredTokensAreRemovedByTheCleanupOnly() throws Exception {
    String email = "cleanup-" + System.nanoTime() + "@example.com";
    authService.register(new SignUpRequestDto(email, "a password"));
    verify(mail, timeout(5_000)).sendEmailVerification(eq(email), anyString());
    var user = users.findByEmail(email).orElseThrow();
    transactions.executeWithoutResult(s -> tokens.findAll().stream()
        .filter(t -> t.getUser().getId().equals(user.getId()))
        .forEach(t -> t.setExpiresAt(Instant.now().minusSeconds(1))));
    assertThat(tokens.findAll()).anyMatch(t -> t.getUser().getId().equals(user.getId()));

    verificationService.deleteExpiredTokens();

    assertThat(tokens.findAll()).noneMatch(t -> t.getUser().getId().equals(user.getId()));
  }
}
