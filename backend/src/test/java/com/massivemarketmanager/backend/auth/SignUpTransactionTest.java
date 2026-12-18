package com.massivemarketmanager.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

import com.massivemarketmanager.backend.auth.AuthMailEvents.VerificationMailRequested;
import com.massivemarketmanager.backend.config.PasswordConfig;
import com.massivemarketmanager.backend.user.AccountStatus;
import com.massivemarketmanager.backend.user.UserMapperImpl;
import com.massivemarketmanager.backend.user.UserRepository;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Import;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Sign-up and confirmation against a real database and real transactions (H2): mails go out only
 * after commit, never for a rolled-back transaction, and the stored data is what the design (D16
 * of #102) relies on. Test methods run without a surrounding transaction, so the service's own
 * transactions commit.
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
  @Autowired PasswordEncoder encoder;

  @MockitoBean MailService mail;
  @MockitoBean TokenService tokenService;

  private static String address(String prefix) {
    return prefix + "-" + System.nanoTime() + "@example.com";
  }

  /** Signs the address up and returns the token of the mail that went out. */
  private String signUpAndCatchLink(String email, int nth) throws Exception {
    authService.register(new SignUpRequestDto(email));
    var token = ArgumentCaptor.forClass(String.class);
    verify(mail, timeout(5_000).times(nth)).sendEmailVerification(eq(email), token.capture());
    List<String> all = token.getAllValues();
    return all.get(all.size() - 1);
  }

  @Test
  void signUpStoresNoPasswordAndOnlyTheTokenDigest() throws Exception {
    String email = address("tx");
    String token = signUpAndCatchLink(email, 1);

    var user = users.findByEmail(email).orElseThrow();
    var stored = tokens.findByTokenHash(SecureTokens.sha256Hex(token)).orElseThrow();
    assertThat(user.getAccountStatus()).isEqualTo(AccountStatus.PENDING);
    assertThat(user.getPasswordHash()).isNull();
    assertThat(stored.getTokenHash()).isNotEqualTo(token);
    assertThat(stored.getPurpose()).isEqualTo(TokenPurpose.SIGN_UP);

    verificationService.verify(token, email, "the owner's own password");

    var active = users.findByEmail(email).orElseThrow();
    assertThat(active.getAccountStatus()).isEqualTo(AccountStatus.ACTIVE);
    assertThat(encoder.matches("the owner's own password", active.getPasswordHash())).isTrue();
    verify(mail, timeout(5_000)).sendAccountActivated(email);
  }

  /**
   * Pre-registration takeover and lockout, end to end: someone else keeps signing the address up;
   * every mail lands in the owner's inbox and any of them lets the owner choose the password.
   */
  @Test
  void anAttackerTriggeredLinkWorksForTheOwnerAndNobodyCanLockTheAddress() throws Exception {
    String email = address("victim");
    String attackersLink = signUpAndCatchLink(email, 1);        // triggered by the attacker
    for (int i = 0; i < 5; i++) {
      authService.register(new SignUpRequestDto(email));         // the attacker keeps going
    }
    var user = users.findByEmail(email).orElseThrow();
    assertThat(tokens.countLive(user, TokenPurpose.SIGN_UP, Instant.now()))
        .isEqualTo(VerificationService.MAX_LIVE_ATTEMPTS);       // at the cap: no more mails

    verificationService.verify(attackersLink, email, "the owner's own password"); // the owner

    var active = users.findByEmail(email).orElseThrow();
    assertThat(active.getAccountStatus()).isEqualTo(AccountStatus.ACTIVE);
    assertThat(encoder.matches("the owner's own password", active.getPasswordHash())).isTrue();
    assertThat(tokens.countLive(user, TokenPurpose.SIGN_UP, Instant.now())).isZero();
  }

  @Test
  void anOlderLinkAfterConfirmationSaysAlreadyConfirmed() throws Exception {
    String email = address("two-links");
    String first = signUpAndCatchLink(email, 1);
    String second = signUpAndCatchLink(email, 2);

    verificationService.verify(second, email, "the owner's own password");

    assertThatThrownBy(() -> verificationService.check(first)).hasMessage("ALREADY_CONFIRMED");
    assertThatThrownBy(() -> verificationService.verify(first, email, "someone else's password"))
        .hasMessage("ALREADY_CONFIRMED");
    assertThat(encoder.matches("the owner's own password",
        users.findByEmail(email).orElseThrow().getPasswordHash())).isTrue();
  }

  @Test
  void aWrongAddressIsCountedAndKillsTheLinkAfterFiveTries() throws Exception {
    String email = address("leaked");
    String link = signUpAndCatchLink(email, 1);

    for (int i = 0; i < VerificationService.MAX_FAILED_CHECKS; i++) {
      assertThatThrownBy(() -> verificationService.verify(link, "guess@example.com", "a password!!"))
          .hasMessage("INVALID_LINK_OR_EMAIL");
    }
    assertThatThrownBy(() -> verificationService.verify(link, email, "a password!!")).hasMessage("INVALID_LINK");
    assertThat(users.findByEmail(email).orElseThrow().getAccountStatus()).isEqualTo(AccountStatus.PENDING);
  }

  @Test
  void noMoreThanTheDailyNumberOfMailsPerAddress() throws Exception {
    String email = address("daily");
    signUpAndCatchLink(email, 1);
    var user = users.findByEmail(email).orElseThrow();
    // Age the existing links out of the live window, but keep them inside the last 24 hours.
    for (int i = 1; i < VerificationService.MAX_MAILS_PER_DAY; i++) {
      transactions.executeWithoutResult(s -> tokens.findAll().stream()
          .filter(t -> t.getUser().getId().equals(user.getId()))
          .forEach(t -> t.setExpiresAt(Instant.now().minusSeconds(1))));
      signUpAndCatchLink(email, i + 1);
    }
    transactions.executeWithoutResult(s -> tokens.findAll().stream()
        .filter(t -> t.getUser().getId().equals(user.getId()))
        .forEach(t -> t.setExpiresAt(Instant.now().minusSeconds(1))));

    authService.register(new SignUpRequestDto(email));

    verify(mail, after(1_000).times(VerificationService.MAX_MAILS_PER_DAY))
        .sendEmailVerification(eq(email), anyString());
  }

  @Test
  void noMailForARolledBackTransaction() throws Exception {
    transactions.executeWithoutResult(status -> {
      events.publishEvent(new VerificationMailRequested("rolled-back@example.com", "tok"));
      status.setRollbackOnly();
    });

    verify(mail, after(1_000).never()).sendEmailVerification(anyString(), anyString());
  }

  @Test
  void tokensOlderThanADayAreRemovedByTheCleanupOnly() throws Exception {
    String email = address("cleanup");
    signUpAndCatchLink(email, 1);
    var user = users.findByEmail(email).orElseThrow();
    transactions.executeWithoutResult(s -> tokens.findAll().stream()
        .filter(t -> t.getUser().getId().equals(user.getId()))
        .forEach(t -> t.setCreatedAt(Instant.now().minusSeconds(25 * 3600))));

    verificationService.deleteOldTokens();

    assertThat(tokens.findAll()).noneMatch(t -> t.getUser().getId().equals(user.getId()));
  }
}
