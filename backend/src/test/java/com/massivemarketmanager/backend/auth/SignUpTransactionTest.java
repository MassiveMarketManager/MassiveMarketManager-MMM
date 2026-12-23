package com.massivemarketmanager.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.massivemarketmanager.backend.PostgresTestDatabase;
import com.massivemarketmanager.backend.config.PasswordConfig;
import com.massivemarketmanager.backend.config.TimeConfig;
import com.massivemarketmanager.backend.limits.KnownDevices;
import com.massivemarketmanager.backend.limits.LimitConfig;
import com.massivemarketmanager.backend.limits.Limiter;
import com.massivemarketmanager.backend.limits.SignInGuard;
import com.massivemarketmanager.backend.user.AccountStatus;
import com.massivemarketmanager.backend.user.UserMapperImpl;
import com.massivemarketmanager.backend.user.UserRepository;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.mail.MailSendException;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Sign-up, outbox and confirmation against PostgreSQL and real transactions (sign-up uses an
 * advisory lock, which H2 does not have). The outbox worker is run by hand, so every step is
 * deterministic. Test methods run without a surrounding transaction, so the services' own
 * transactions commit.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import({AuthService.class, VerificationService.class, PasswordBlocklist.class, AuthMailOutbox.class, AuthMailWorker.class,
    UserMapperImpl.class, PasswordConfig.class, TimeConfig.class, LimitConfig.class, Limiter.class, SignInGuard.class,
    KnownDevices.class, PublicSignUp.class})
@TestPropertySource(properties = {"security.jwt.secret=dGhlIHNlY3JldCBvZiB0aGUgdGVzdHMsIDMyIGJ5dGVzIQ==",
    "app.auth.public-sign-up=open"})
class SignUpTransactionTest extends PostgresTestDatabase {

  @Autowired AuthService authService;
  @Autowired VerificationService verificationService;
  @Autowired AuthMailWorker worker;
  @Autowired UserRepository users;
  @Autowired EmailVerificationTokenRepository tokens;
  @Autowired AuthMailRepository outbox;
  @Autowired TransactionTemplate transactions;
  @Autowired PasswordEncoder encoder;

  @MockitoBean MailService mail;
  @MockitoBean PwnedPasswords pwned; // no network in tests
  @MockitoBean TokenService tokenService;
  @MockitoBean RefreshTokenRepository refreshTokens;

  private static String address(String prefix) {
    return prefix + "-" + System.nanoTime() + "@example.com";
  }

  /** Runs the worker until nothing is due (it claims a few rows at a time). */
  private void drain() {
    for (int i = 0; i < 20; i++) {
      worker.sendDue();
      Instant now = Instant.now();
      if (outbox.findAll().stream().allMatch(m -> m.getNextAttemptAt().isAfter(now))) {
        return;
      }
    }
  }

  /** Runs the worker and returns the tokens of all sign-up mails sent to the address so far. */
  private List<String> sentLinks(String email, int expected) throws Exception {
    drain();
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
    drain();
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
      transactions.executeWithoutResult(s -> outbox.findAll().stream()
          .filter(m -> m.getRecipient().equals(email)).forEach(m -> m.setNextAttemptAt(Instant.now())));
      drain();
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

    drain();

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

  /** A worker whose lease ran out and whose row was claimed again must not complete that row. */
  @Test
  void aWorkerThatLostItsClaimDoesNotCompleteTheRow() throws Exception {
    String email = address("lost-claim");
    authService.register(new SignUpRequestDto(email));
    var mine = worker.claimBatch().stream().filter(c -> c.recipient().equals(email)).findFirst().orElseThrow();
    String placeholder = tokens.findById(mine.tokenId()).orElseThrow().getTokenHash();
    transactions.executeWithoutResult(s -> outbox.findById(mine.id()).orElseThrow().setClaimId(UUID.randomUUID()));

    worker.send(mine);

    verify(mail).sendEmailVerification(eq(email), anyString()); // this mail went out, but its link
    assertThat(tokens.findById(mine.tokenId()).orElseThrow().getTokenHash()).isEqualTo(placeholder); // stays invalid
    assertThat(outbox.findById(mine.id())).isPresent(); // the other worker completes the row
    transactions.executeWithoutResult(s -> outbox.deleteById(mine.id()));
  }

  /** Claims alone (a process that dies after every claim) use up no attempts. */
  @Test
  void claimsWithoutAResultUseUpNoAttempts() {
    String email = address("crash-loop");
    authService.register(new SignUpRequestDto(email));
    for (int i = 0; i < AuthMailWorker.MAX_ATTEMPTS + 2; i++) {
      transactions.executeWithoutResult(s -> outbox.findAll().stream()
          .filter(m -> m.getRecipient().equals(email)).forEach(m -> m.setNextAttemptAt(Instant.now()))); // lease over
      assertThat(worker.claimBatch()).anyMatch(c -> c.recipient().equals(email)); // then the process dies
    }

    assertThat(outbox.findAll()).filteredOn(m -> m.getRecipient().equals(email))
        .singleElement().extracting(AuthMail::getAttempts).isEqualTo(0);
    transactions.executeWithoutResult(s -> outbox.findAll().stream()
        .filter(m -> m.getRecipient().equals(email)).forEach(outbox::delete));
  }

  @Test
  void noLinkIsSentForAnAccountBlockedWhileItsMailWaited() throws Exception {
    String email = address("blocked");
    authService.register(new SignUpRequestDto(email));
    transactions.executeWithoutResult(s -> users.findByEmail(email).orElseThrow().setAccountStatus(AccountStatus.BLOCKED));

    drain();

    verify(mail, never()).sendEmailVerification(eq(email), anyString());
    assertThat(outbox.findAll()).noneMatch(m -> m.getRecipient().equals(email));
  }

  /** The mail says how long the link works; that time counts from sending, not from queueing. */
  @Test
  void aLinkIsValidForItsFullLifetimeCountedFromSending() throws Exception {
    String email = address("late");
    authService.register(new SignUpRequestDto(email));
    Long userId = users.findByEmail(email).orElseThrow().getId();
    transactions.executeWithoutResult(s -> tokens.findAll().stream() // as if it had waited 7 hours
        .filter(t -> t.getUser().getId().equals(userId))
        .forEach(t -> t.setExpiresAt(Instant.now().plusSeconds(3600))));
    Instant beforeSending = Instant.now();

    String link = sentLinks(email, 1).get(0);

    assertThat(tokens.findByTokenHash(SecureTokens.sha256Hex(link)).orElseThrow().getExpiresAt())
        .isAfterOrEqualTo(beforeSending.plus(VerificationService.TOKEN_LIFETIME));
  }

  /** Sign-in upgrades a hash made with older parameters, and never overwrites a newer password. */
  @Test
  void signInUpgradesAnOldHashButNotOneThatChangedMeanwhile() throws Exception {
    String email = address("upgrade");
    String password = "the owner's own password";
    authService.register(new SignUpRequestDto(email));
    verificationService.verify(sentLinks(email, 1).get(0), email, password);
    Long id = users.findByEmail(email).orElseThrow().getId();
    String weak = new Argon2PasswordEncoder(16, 32, 1, 8192, 1).encode(password);
    transactions.executeWithoutResult(s -> users.findById(id).orElseThrow().setPasswordHash(weak));

    when(tokenService.createAccessToken(any())).thenReturn(new TokenService.AccessToken("a", Instant.now()));
    when(tokenService.rotateRefreshToken(any())).thenReturn(new TokenService.RefreshTokenView("r", Instant.now()));

    authService.signIn(new SignInRequestDto(email, password), "203.0.113.7", null);

    String upgraded = users.findById(id).orElseThrow().getPasswordHash();
    assertThat(upgraded).startsWith("$argon2id$v=19$m=19456,t=2,p=1$");
    assertThat(encoder.matches(password, upgraded)).isTrue();
    // Compare-and-set: the hash that was checked is no longer the stored one, so nothing changes.
    assertThat(transactions.<Integer>execute(s -> users.replacePasswordHash(id, weak, "other"))).isZero();
    assertThat(users.findById(id).orElseThrow().getPasswordHash()).isEqualTo(upgraded);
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
