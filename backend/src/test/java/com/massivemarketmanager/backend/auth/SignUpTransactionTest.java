package com.massivemarketmanager.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.massivemarketmanager.backend.config.PasswordConfig;
import com.massivemarketmanager.backend.config.TimeConfig;
import com.massivemarketmanager.backend.user.AccountStatus;
import com.massivemarketmanager.backend.user.UserMapperImpl;
import com.massivemarketmanager.backend.user.UserRepository;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.mail.MailSendException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Sign-up, outbox and confirmation against a real database and real transactions (H2). The outbox
 * worker is run by hand, so every step is deterministic. Test methods run without a surrounding
 * transaction, so the services' own transactions commit.
 */
@DataJpaTest
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import({AuthService.class, VerificationService.class, AuthMailOutbox.class, AuthMailWorker.class,
    UserMapperImpl.class, PasswordConfig.class, TimeConfig.class})
class SignUpTransactionTest {

  @Autowired AuthService authService;
  @Autowired VerificationService verificationService;
  @Autowired AuthMailWorker worker;
  @Autowired UserRepository users;
  @Autowired EmailVerificationTokenRepository tokens;
  @Autowired AuthMailRepository outbox;
  @Autowired TransactionTemplate transactions;
  @Autowired PasswordEncoder encoder;

  @MockitoBean MailService mail;
  @MockitoBean TokenService tokenService;
  @MockitoBean RefreshTokenRepository refreshTokens;

  private static String address(String prefix) {
    return prefix + "-" + System.nanoTime() + "@example.com";
  }

  /** Runs the worker and returns the tokens of all sign-up mails sent to the address so far. */
  private List<String> sentLinks(String email, int expected) throws Exception {
    worker.sendDue();
    var token = ArgumentCaptor.forClass(String.class);
    verify(mail, times(expected)).sendEmailVerification(eq(email), token.capture());
    return token.getAllValues();
  }

  private void expireLinksOf(String email) {
    var user = users.findByEmail(email).orElseThrow();
    transactions.executeWithoutResult(s -> tokens.findAll().stream()
        .filter(t -> t.getUser().getId().equals(user.getId()))
        .forEach(t -> t.setExpiresAt(Instant.now().minusSeconds(1))));
  }

  @Test
  void signUpQueuesTheMailAndTheTokenExistsOnlyAfterSending() throws Exception {
    String email = address("tx");
    authService.register(new SignUpRequestDto(email));

    // Before sending: a pending account without password, one outbox row, no usable token.
    var user = users.findByEmail(email).orElseThrow();
    assertThat(user.getAccountStatus()).isEqualTo(AccountStatus.PENDING);
    assertThat(user.getPasswordHash()).isNull();
    assertThat(outbox.findAll()).anyMatch(m -> m.getRecipient().equals(email));
    verify(mail, never()).sendEmailVerification(eq(email), anyString());

    String token = sentLinks(email, 1).get(0);
    assertThat(outbox.findAll()).noneMatch(m -> m.getRecipient().equals(email));
    assertThat(tokens.findByTokenHash(SecureTokens.sha256Hex(token))).isPresent();

    verificationService.verify(token, email, "the owner's own password");

    var active = users.findByEmail(email).orElseThrow();
    assertThat(active.getAccountStatus()).isEqualTo(AccountStatus.ACTIVE);
    assertThat(encoder.matches("the owner's own password", active.getPasswordHash())).isTrue();
    worker.sendDue();
    verify(mail).sendAccountActivated(email);
  }

  /**
   * Pre-registration and lockout, end to end: someone else keeps signing the address up; every
   * mail lands in the owner's inbox and any of them lets the owner choose the password.
   */
  @Test
  void anAttackerTriggeredLinkWorksForTheOwner() throws Exception {
    String email = address("victim");
    for (int i = 0; i < 5; i++) {
      authService.register(new SignUpRequestDto(email)); // the attacker
    }
    List<String> links = sentLinks(email, VerificationService.MAX_LIVE_LINKS); // only 2 mails

    verificationService.verify(links.get(0), email, "the owner's own password"); // the owner

    var active = users.findByEmail(email).orElseThrow();
    assertThat(active.getAccountStatus()).isEqualTo(AccountStatus.ACTIVE);
    assertThat(encoder.matches("the owner's own password", active.getPasswordHash())).isTrue();
    assertThatThrownBy(() -> verificationService.check(links.get(1))).hasMessage("ALREADY_CONFIRMED");
  }

  /** The invariant of H1: no time window in which the address has no live link and gets no mail. */
  @Test
  void assoonAsNoLinkIsLiveTheNextSignUpSendsOne() throws Exception {
    String email = address("invariant");
    for (int round = 1; round <= 4; round++) {
      for (int i = 0; i < 3; i++) {
        authService.register(new SignUpRequestDto(email));
      }
      sentLinks(email, round * VerificationService.MAX_LIVE_LINKS);
      expireLinksOf(email); // e.g. 8 hours later
    }
    // Eight mails in "four periods": no daily cap that could lock the address.
    authService.register(new SignUpRequestDto(email));
    sentLinks(email, 4 * VerificationService.MAX_LIVE_LINKS + 1);
  }

  /** A mail that cannot be delivered is retried, and after the last attempt frees the slot. */
  @Test
  void anUndeliverableLinkIsRetriedThenVoidedSoTheAddressIsNotLocked() throws Exception {
    String email = address("undeliverable");
    doThrow(new MailSendException("smtp down")).when(mail).sendEmailVerification(eq(email), anyString());
    authService.register(new SignUpRequestDto(email));
    authService.register(new SignUpRequestDto(email));
    var user = users.findByEmail(email).orElseThrow();
    assertThat(verificationService.countLive(user, Instant.now())).isEqualTo(2);

    for (int i = 0; i < AuthMailWorker.MAX_ATTEMPTS; i++) {
      transactions.executeWithoutResult(s -> outbox.findAll().forEach(m -> m.setNextAttemptAt(Instant.now())));
      worker.sendDue();
    }

    assertThat(verificationService.countLive(user, Instant.now())).isZero();
    assertThat(outbox.findAll()).noneMatch(m -> m.getRecipient().equals(email));
    reset(mail);
    authService.register(new SignUpRequestDto(email)); // the owner can get a link again at once
    sentLinks(email, 1);
  }

  /** If the link was used through another mail before this one was sent, it is not sent at all. */
  @Test
  void aQueuedLinkWhoseAccountIsAlreadyConfirmedIsDropped() throws Exception {
    String email = address("dropped");
    authService.register(new SignUpRequestDto(email));
    String first = sentLinks(email, 1).get(0);
    authService.register(new SignUpRequestDto(email)); // queued, not sent yet
    verificationService.verify(first, email, "the owner's own password");

    worker.sendDue();

    verify(mail, times(1)).sendEmailVerification(eq(email), anyString());
    assertThat(outbox.findAll()).noneMatch(m -> m.getRecipient().equals(email) && m.getToken() != null);
  }

  @Test
  void aWrongAddressIsCountedAndKillsTheLinkAfterFiveTries() throws Exception {
    String email = address("leaked");
    authService.register(new SignUpRequestDto(email));
    String link = sentLinks(email, 1).get(0);

    for (int i = 0; i < VerificationService.MAX_FAILED_CHECKS; i++) {
      assertThatThrownBy(() -> verificationService.verify(link, "guess@example.com", "a password!!"))
          .hasMessage("INVALID_LINK_OR_EMAIL");
    }
    assertThatThrownBy(() -> verificationService.verify(link, email, "a password!!")).hasMessage("INVALID_LINK");
    assertThat(users.findByEmail(email).orElseThrow().getAccountStatus()).isEqualTo(AccountStatus.PENDING);
  }

  /** Typos must not lock the owner out: links killed by wrong addresses hold no slot. */
  @Test
  void twoExhaustedLinksThenSignUpSendsANewOne() throws Exception {
    String email = address("typos");
    authService.register(new SignUpRequestDto(email));
    authService.register(new SignUpRequestDto(email));
    List<String> links = sentLinks(email, VerificationService.MAX_LIVE_LINKS);
    for (String link : links) {
      for (int i = 0; i < VerificationService.MAX_FAILED_CHECKS; i++) {
        assertThatThrownBy(() -> verificationService.verify(link, "typo@example.com", "a password!!"))
            .hasMessage("INVALID_LINK_OR_EMAIL");
      }
    }

    authService.register(new SignUpRequestDto(email));
    String fresh = sentLinks(email, VerificationService.MAX_LIVE_LINKS + 1).get(VerificationService.MAX_LIVE_LINKS);
    verificationService.verify(fresh, email, "the owner's own password");
    assertThat(users.findByEmail(email).orElseThrow().getAccountStatus()).isEqualTo(AccountStatus.ACTIVE);
  }

  @Test
  void aRolledBackSignUpQueuesNothing() {
    String email = address("rolled-back");
    transactions.executeWithoutResult(status -> {
      authService.register(new SignUpRequestDto(email)); // joins this transaction
      status.setRollbackOnly();
    });

    assertThat(outbox.findAll()).noneMatch(m -> m.getRecipient().equals(email));
    assertThat(users.findByEmail(email)).isEmpty();
  }

  @Test
  void tokensOlderThanTheRetentionAreRemovedByTheCleanupOnly() throws Exception {
    String email = address("cleanup");
    authService.register(new SignUpRequestDto(email));
    sentLinks(email, 1);
    var user = users.findByEmail(email).orElseThrow();
    transactions.executeWithoutResult(s -> tokens.findAll().stream()
        .filter(t -> t.getUser().getId().equals(user.getId()))
        .forEach(t -> t.setCreatedAt(Instant.now().minus(VerificationService.RETENTION).minusSeconds(60))));

    verificationService.deleteOldTokens();

    assertThat(tokens.findAll()).noneMatch(t -> t.getUser().getId().equals(user.getId()));
  }
}
