package com.massivemarketmanager.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.massivemarketmanager.backend.PostgresTestDatabase;
import com.massivemarketmanager.backend.auth.InvitationService.Outcome;
import com.massivemarketmanager.backend.config.PasswordConfig;
import com.massivemarketmanager.backend.config.TimeConfig;
import com.massivemarketmanager.backend.limits.KnownDevices;
import com.massivemarketmanager.backend.limits.LimitConfig;
import com.massivemarketmanager.backend.limits.Limiter;
import com.massivemarketmanager.backend.limits.SignInGuard;
import com.massivemarketmanager.backend.user.AccountStatus;
import com.massivemarketmanager.backend.user.User;
import com.massivemarketmanager.backend.user.UserMapperImpl;
import com.massivemarketmanager.backend.user.UserRepository;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Invitations (#244) on PostgreSQL with real transactions, while public sign-up is closed: no setting
 * opens it here. The outbox worker is run by hand.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import({AuthService.class, VerificationService.class, PasswordBlocklist.class, AuthMailOutbox.class, AuthMailWorker.class,
    UserMapperImpl.class, PasswordConfig.class, TimeConfig.class, LimitConfig.class, Limiter.class, SignInGuard.class,
    KnownDevices.class, PublicSignUp.class, InvitationService.class})
@TestPropertySource(properties = "security.jwt.secret=dGhlIHNlY3JldCBvZiB0aGUgdGVzdHMsIDMyIGJ5dGVzIQ==")
class InvitationPostgresTest extends PostgresTestDatabase {

  private static final String PASSWORD = "the owner's own password";

  @Autowired InvitationService invitations;
  @Autowired AuthService authService;
  @Autowired VerificationService verificationService;
  @Autowired AuthMailWorker worker;
  @Autowired UserRepository users;
  @Autowired EmailVerificationTokenRepository tokens;
  @Autowired AuthMailRepository outbox;
  @Autowired AuthMailOutbox mails;
  @Autowired SecurityEventRepository events;
  @Autowired TransactionTemplate transactions;
  @Autowired JdbcTemplate jdbc;
  @Autowired Clock clock;

  @MockitoBean MailService mail;
  @MockitoBean PwnedPasswords pwned; // no network in tests
  @MockitoBean TokenService tokenService;

  /** The database is shared: mails other tests left behind must not take the places in a batch. */
  @BeforeEach
  void nothingElseIsDue() {
    drain();
  }

  private static String address(String prefix) {
    return prefix + "-" + System.nanoTime() + "@example.com";
  }

  private void drain() {
    for (int i = 0; i < 20; i++) {
      worker.sendDue();
      Instant now = Instant.now();
      if (outbox.findAll().stream().allMatch(m -> m.getNextAttemptAt().isAfter(now))) {
        return;
      }
    }
  }

  /** Runs the worker and returns the tokens of all invitations sent to the address so far. */
  private List<String> sentInvitations(String email, int expected) throws Exception {
    drain();
    var token = ArgumentCaptor.forClass(String.class);
    verify(mail, times(expected)).sendInvitation(eq(email), token.capture());
    return token.getAllValues();
  }

  private User user(String email) {
    return users.findByEmail(email).orElseThrow();
  }

  /** A link from the time when public sign-up was open. */
  private void signUpLink(String email) {
    transactions.executeWithoutResult(s -> {
      var user = users.findByEmail(email).orElseGet(() -> users.save(User.builder().email(email).build()));
      assertThat(verificationService.issueLink(user)).isTrue();
    });
  }

  private List<SecurityEvent.Kind> eventsOf(Long userId) {
    return events.findByUserIdOrderById(userId).stream().map(SecurityEvent::getKind).toList();
  }

  private EmailVerificationToken stored(String token) {
    return tokens.findByTokenHash(SecureTokens.sha256Hex(token)).orElseThrow();
  }

  // ----- inviting -----

  @Test
  void anInvitedPersonConfirmsChoosesAPasswordAndSignsIn() throws Exception {
    String email = address("invited");
    when(tokenService.startSession(any())).thenReturn(Optional.of(
        new TokenService.Tokens(new TokenService.AccessToken("a", Instant.now()), "r", Instant.now(),
            Duration.ofHours(1), null, 10)));

    assertThat(invitations.invite(email)).isEqualTo(Outcome.INVITED);
    assertThat(user(email).getAccountStatus()).isEqualTo(AccountStatus.PENDING);
    verify(mail, never()).sendInvitation(any(), any()); // only queued

    String link = sentInvitations(email, 1).getFirst();
    verificationService.check(link);
    verificationService.verify(link, email, PASSWORD);

    assertThat(user(email).getAccountStatus()).isEqualTo(AccountStatus.ACTIVE);
    assertThat(authService.signIn(new SignInRequestDto(email, PASSWORD), "203.0.113.7", null).tokens().accessToken()).isEqualTo("a");
    verify(mail, never()).sendEmailVerification(eq(email), anyString());
    assertThat(invitations.invite(email)).isEqualTo(Outcome.ALREADY_ACTIVE);
    assertThat(invitations.revoke(email)).isEqualTo(Outcome.ALREADY_ACTIVE);
    assertThat(eventsOf(user(email).getId())).containsExactly(SecurityEvent.Kind.INVITED);
  }

  /** 24 hours in both places: a mail that waited for hours still has its full time after sending. */
  @Test
  void anInvitationIsValidFor24HoursCountedFromSending() throws Exception {
    String email = address("lifetime");
    invitations.invite(email);
    Long id = user(email).getId();
    assertThat(jdbc.queryForObject("select expires_at - created_at = interval '24 hours' from email_verification_tokens "
        + "where user_id = ?", Boolean.class, id)).isTrue();
    jdbc.update("update email_verification_tokens set expires_at = now() + interval '1 hour' where user_id = ?", id);
    Instant before = Instant.now();

    String link = sentInvitations(email, 1).getFirst();

    assertThat(stored(link).getExpiresAt()).isBetween(before.plus(Duration.ofHours(24)), Instant.now().plus(Duration.ofHours(24)));
  }

  /** The page can still say why a link does not work, a day after an invitation has expired. */
  @Test
  void anExpiredInvitationIsRefusedAndStillExplainedAfterTheCleanUp() throws Exception {
    String email = address("expired");
    invitations.invite(email);
    String link = sentInvitations(email, 1).getFirst();
    jdbc.update("update email_verification_tokens set created_at = ?, expires_at = ? where user_id = ?",
        Timestamp.from(Instant.now().minus(Duration.ofHours(48))), Timestamp.from(Instant.now().minus(Duration.ofHours(24))),
        user(email).getId());

    verificationService.deleteOldTokens();

    assertThatThrownBy(() -> verificationService.check(link)).hasMessage("LINK_EXPIRED");
    assertThatThrownBy(() -> verificationService.verify(link, email, PASSWORD)).hasMessage("LINK_EXPIRED");
    assertThat(user(email).getAccountStatus()).isEqualTo(AccountStatus.PENDING);
    assertThat(invitations.invite(email)).isEqualTo(Outcome.INVITED); // and it holds no slot
  }

  @Test
  void aThirdInvitationIsRefusedWhileTwoAreValid() throws Exception {
    String email = address("two");
    assertThat(invitations.invite(email)).isEqualTo(Outcome.INVITED);
    assertThat(invitations.invite(email)).isEqualTo(Outcome.INVITED);
    assertThat(invitations.invite(email)).isEqualTo(Outcome.TWO_VALID_LINKS);

    sentInvitations(email, 2);
    assertThat(eventsOf(user(email).getId())).containsExactly(SecurityEvent.Kind.INVITED, SecurityEvent.Kind.INVITED);
  }

  /** Whoever signed the address up before cannot block the invitation; confirming ends all links. */
  @Test
  void signUpLinksDoNotCountAndEndWithTheConfirmation() throws Exception {
    String email = address("both");
    signUpLink(email);
    signUpLink(email);

    assertThat(invitations.invite(email)).isEqualTo(Outcome.INVITED);
    assertThat(invitations.invite(email)).isEqualTo(Outcome.INVITED);
    List<String> links = sentInvitations(email, 2);
    verificationService.verify(links.getFirst(), email, PASSWORD);

    assertThatThrownBy(() -> verificationService.check(links.getLast())).hasMessage("ALREADY_CONFIRMED");
    assertThat(jdbc.queryForObject("select count(*) from email_verification_tokens where user_id = ? and not used",
        Long.class, user(email).getId())).isZero();
  }

  @Test
  void blockedAndDeletedAccountsAreNotInvited() {
    for (var status : List.of(AccountStatus.BLOCKED, AccountStatus.DELETED)) {
      String email = address("closed");
      transactions.executeWithoutResult(s -> users.save(User.builder().email(email).accountStatus(status).build()));

      assertThat(invitations.invite(email)).isEqualTo(Outcome.valueOf(status.name()));

      assertThat(user(email).getAccountStatus()).isEqualTo(status);
      assertThat(outbox.findAll()).noneMatch(m -> m.getRecipient().equals(email));
      assertThat(eventsOf(user(email).getId())).isEmpty();
    }
  }

  @Test
  void simultaneousInvitationsCreateOneAccountAndAtMostTwoLinks() throws Exception {
    String email = address("at-once");
    List<Callable<Outcome>> tasks = new ArrayList<>();
    for (int i = 0; i < 20; i++) {
      tasks.add(() -> invitations.invite(email));
    }

    long invited = atOnce(tasks).stream().filter(Outcome.INVITED::equals).count();

    assertThat(invited).isBetween(1L, 2L);
    assertThat(eventsOf(user(email).getId())).hasSize((int) invited);
    sentInvitations(email, (int) invited);
  }

  // ----- public sign-up closed -----

  /** Links from the time when sign-up was open are not sent any more, and not accepted. */
  @Test
  void signUpLinksStopWorkingWhilePublicSignUpIsClosed() throws Exception {
    String email = address("old-link");
    signUpLink(email);
    drain();
    verify(mail, never()).sendEmailVerification(eq(email), anyString());
    assertThat(outbox.findAll()).noneMatch(m -> m.getRecipient().equals(email)); // dropped, not retried

    jdbc.update("update email_verification_tokens set token_hash = ? where user_id = ?", // as if sent while open
        SecureTokens.sha256Hex(email), user(email).getId());
    assertThatThrownBy(() -> verificationService.check(email)).hasMessage("INVALID_LINK");
    assertThatThrownBy(() -> verificationService.verify(email, email, PASSWORD)).hasMessage("INVALID_LINK");
    assertThat(user(email).getAccountStatus()).isEqualTo(AccountStatus.PENDING);
  }

  // ----- revoking -----

  @Test
  void aRevokedInvitationCannotBeUsed() throws Exception {
    String email = address("revoked");
    invitations.invite(email);
    invitations.invite(email);
    List<String> links = sentInvitations(email, 2);

    assertThat(invitations.revoke(email)).isEqualTo(Outcome.REVOKED);

    for (String link : links) {
      assertThatThrownBy(() -> verificationService.check(link)).hasMessage("INVALID_LINK");
      assertThatThrownBy(() -> verificationService.verify(link, email, PASSWORD)).hasMessage("INVALID_LINK");
    }
    assertThat(user(email).getAccountStatus()).isEqualTo(AccountStatus.PENDING);
    assertThat(user(email).getPasswordHash()).isNull();
    assertThat(eventsOf(user(email).getId())).containsExactly(SecurityEvent.Kind.INVITED, SecurityEvent.Kind.INVITED,
        SecurityEvent.Kind.INVITATION_REVOKED);
    assertThat(invitations.revoke(email)).isEqualTo(Outcome.NOTHING_TO_REVOKE);
    assertThat(invitations.invite(email)).isEqualTo(Outcome.INVITED); // starts over
  }

  /** Whoever opens the old mail after confirming through a later one is told to sign in. */
  @Test
  void aRevokedInvitationSaysAlreadyConfirmedOnceALaterOneWasUsed() throws Exception {
    String email = address("invited-again");
    invitations.invite(email);
    String revoked = sentInvitations(email, 1).getFirst();
    assertThat(invitations.revoke(email)).isEqualTo(Outcome.REVOKED);
    assertThat(invitations.invite(email)).isEqualTo(Outcome.INVITED);
    String later = sentInvitations(email, 2).getLast();
    assertThatThrownBy(() -> verificationService.check(revoked)).hasMessage("INVALID_LINK");

    verificationService.verify(later, email, PASSWORD);

    String passwordHash = user(email).getPasswordHash();
    assertThatThrownBy(() -> verificationService.check(revoked)).hasMessage("ALREADY_CONFIRMED");
    assertThatThrownBy(() -> verificationService.verify(revoked, email, "another password!!")).hasMessage("ALREADY_CONFIRMED");
    assertThat(user(email).getPasswordHash()).isEqualTo(passwordHash);
  }

  @Test
  void aRevokedInvitationWhoseMailIsStillQueuedIsNotSent() throws Exception {
    String email = address("queued");
    invitations.invite(email);

    assertThat(invitations.revoke(email)).isEqualTo(Outcome.REVOKED);

    sentInvitations(email, 0);
    assertThat(outbox.findAll()).noneMatch(m -> m.getRecipient().equals(email));
  }

  /** Its time in the outbox is over, but a worker is sending it: that would start its lifetime again. */
  @Test
  void anInvitationBeingSentIsRevokedAlsoIfItHasJustExpired() throws Exception {
    String email = address("sending");
    invitations.invite(email);
    Long id = user(email).getId();
    doAnswer(inv -> {
      jdbc.update("update email_verification_tokens set expires_at = now() - interval '1 second' where user_id = ?", id);
      assertThat(invitations.revoke(email)).isEqualTo(Outcome.REVOKED);
      return null;
    }).when(mail).sendInvitation(eq(email), anyString());

    String link = sentInvitations(email, 1).getFirst(); // the mail arrives

    assertThatThrownBy(() -> verificationService.check(link)).hasMessage("INVALID_LINK");
    assertThat(jdbc.queryForObject("select used from email_verification_tokens where user_id = ?", Boolean.class, id)).isTrue();
  }

  /** The worker has read the link before the revocation is committed and writes it afterwards. */
  @Test
  void aWorkerThatIsJustCompletingDoesNotUndoTheRevocation() throws Exception {
    String email = address("completing");
    invitations.invite(email);
    Long id = user(email).getId();
    var claimed = worker.claimBatch().stream().filter(c -> c.recipient().equals(email)).findFirst().orElseThrow();
    ExecutorService pool = Executors.newSingleThreadExecutor();
    try {
      Future<?> sending = transactions.execute(s -> {
        assertThat(invitations.revoke(email)).isEqualTo(Outcome.REVOKED); // joins this transaction: not committed yet
        Future<?> waiting = pool.submit(() -> worker.send(claimed));
        waitUntilBlocked();
        return waiting;
      });
      sending.get(10, TimeUnit.SECONDS);
    } finally {
      pool.shutdownNow();
    }

    verify(mail).sendInvitation(eq(email), anyString());
    assertThat(jdbc.queryForObject("select used from email_verification_tokens where user_id = ?", Boolean.class, id)).isTrue();
  }

  /** The confirmation is first but not committed yet: the revocation waits for it and tells the truth. */
  @Test
  void aRevocationDuringAConfirmationSaysThatTheAccountIsActive() throws Exception {
    String email = address("confirm-first");
    invitations.invite(email);
    String link = sentInvitations(email, 1).getFirst();
    ExecutorService pool = Executors.newSingleThreadExecutor();
    try {
      Future<Outcome> revocation = transactions.execute(s -> {
        try {
          verificationService.verify(link, email, PASSWORD); // joins this transaction
        } catch (Exception e) {
          throw new IllegalStateException(e);
        }
        Future<Outcome> waiting = pool.submit(() -> invitations.revoke(email));
        waitUntilBlocked();
        return waiting;
      });
      assertThat(revocation.get(10, TimeUnit.SECONDS)).isEqualTo(Outcome.ALREADY_ACTIVE);
    } finally {
      pool.shutdownNow();
    }
    assertThat(eventsOf(user(email).getId())).containsExactly(SecurityEvent.Kind.INVITED);
  }

  /** The other order: the confirmation read a valid link, then the revocation is committed. */
  @Test
  void aConfirmationDuringARevocationIsRefused() throws Exception {
    String email = address("revoke-first");
    invitations.invite(email);
    String link = sentInvitations(email, 1).getFirst();
    ExecutorService pool = Executors.newSingleThreadExecutor();
    try {
      Future<?> confirmation = transactions.execute(s -> {
        assertThat(invitations.revoke(email)).isEqualTo(Outcome.REVOKED); // joins this transaction
        Future<?> waiting = pool.submit(() -> verificationService.verify(link, email, PASSWORD));
        waitUntilBlocked();
        return waiting;
      });
      assertThatThrownBy(() -> confirmation.get(10, TimeUnit.SECONDS)).rootCause().hasMessage("INVALID_LINK");
    } finally {
      pool.shutdownNow();
    }
    assertThat(user(email).getAccountStatus()).isEqualTo(AccountStatus.PENDING);
    assertThat(user(email).getPasswordHash()).isNull();
  }

  /** Either the account is active and the revocation says so, or the link did not work. */
  @RepeatedTest(5)
  void revokingAndConfirmingAtOnceHaveOneWinner() throws Exception {
    String email = address("race");
    invitations.invite(email);
    String link = sentInvitations(email, 1).getFirst();

    List<String> outcomes = atOnce(List.of(
        () -> {
          try {
            verificationService.verify(link, email, PASSWORD);
            return "CONFIRMED";
          } catch (Exception e) {
            return e.getMessage();
          }
        },
        () -> {
          Thread.sleep((long) (Math.random() * 60)); // hashing takes about that long
          return invitations.revoke(email).name();
        }));

    if (outcomes.getFirst().equals("CONFIRMED")) {
      assertThat(outcomes.getLast()).isEqualTo("ALREADY_ACTIVE");
      assertThat(user(email).getAccountStatus()).isEqualTo(AccountStatus.ACTIVE);
    } else {
      assertThat(outcomes).containsExactly("INVALID_LINK", "REVOKED");
      assertThat(user(email).getAccountStatus()).isEqualTo(AccountStatus.PENDING);
      assertThat(user(email).getPasswordHash()).isNull();
    }
  }

  @Test
  void thereIsNothingToRevokeForAnUnknownAddress() {
    assertThat(invitations.revoke(address("unknown"))).isEqualTo(Outcome.NOTHING_TO_REVOKE);
  }

  // ----- events -----

  /** No event, no invitation, and the other way round: both are written in one transaction. */
  @Test
  void ifTheEventCannotBeWrittenNothingElseIsEither() {
    SecurityEventRepository broken = mock(SecurityEventRepository.class);
    when(broken.save(any())).thenThrow(new IllegalStateException("no event"));
    var failing = new InvitationService(users, tokens, mails, broken, transactions, clock);
    String fresh = address("no-event");
    String invited = address("no-revocation");
    invitations.invite(invited);

    assertThatThrownBy(() -> failing.invite(fresh)).hasMessage("no event");
    assertThatThrownBy(() -> failing.revoke(invited)).hasMessage("no event");

    assertThat(users.findByEmail(fresh)).isEmpty();
    assertThat(outbox.findAll()).noneMatch(m -> m.getRecipient().equals(fresh));
    assertThat(jdbc.queryForObject("select used from email_verification_tokens where user_id = ?", Boolean.class,
        user(invited).getId())).isFalse();
  }

  @Test
  void anInvitationThatIsRolledBackLeavesNoEvent() {
    String email = address("rolled-back");
    Long before = jdbc.queryForObject("select count(*) from security_events", Long.class);

    transactions.executeWithoutResult(s -> {
      assertThat(invitations.invite(email)).isEqualTo(Outcome.INVITED); // joins this transaction
      s.setRollbackOnly();
    });

    assertThat(jdbc.queryForObject("select count(*) from security_events", Long.class)).isEqualTo(before);
  }

  /** A column for the address (or anything else that says who it was) must not slip in. */
  @Test
  void eventsContainOnlyTheKindTheAccountNumberAndTheTime() {
    assertThat(jdbc.queryForList("select column_name from information_schema.columns where table_name = 'security_events'",
        String.class)).containsExactlyInAnyOrder("id", "event", "user_id", "occurred_at");
  }

  /** No foreign key: the clean-up (#246) must be able to delete accounts that have events. */
  @Test
  void theCleanUpDeletesAnAccountThatWasInvitedAndNeverConfirmed() {
    String email = address("never-confirmed");
    invitations.invite(email);
    Long id = user(email).getId();
    jdbc.update("delete from email_verification_tokens where user_id = ?", id); // cleaned up after three days
    jdbc.update("update users set created_at = ? where id = ?", LocalDateTime.now().minusDays(4), id);

    verificationService.deleteUnconfirmedAccounts();

    assertThat(users.existsById(id)).isFalse();
    assertThat(eventsOf(id)).containsExactly(SecurityEvent.Kind.INVITED);
  }

  // ----- helpers -----

  private static <T> List<T> atOnce(List<Callable<T>> tasks) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(tasks.size());
    try {
      CountDownLatch start = new CountDownLatch(1);
      List<Future<T>> futures = new ArrayList<>();
      for (Callable<T> task : tasks) {
        futures.add(pool.submit(() -> {
          start.await();
          return task.call();
        }));
      }
      start.countDown();
      List<T> results = new ArrayList<>();
      for (Future<T> f : futures) {
        results.add(f.get(60, TimeUnit.SECONDS));
      }
      return results;
    } finally {
      pool.shutdownNow();
    }
  }

  private void waitUntilBlocked() {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (jdbc.queryForObject("select count(*) from pg_stat_activity where datname = current_database() "
        + "and wait_event_type = 'Lock'", Long.class) == 0) {
      assertThat(System.nanoTime()).as("the other side never waited for the row").isLessThan(deadline);
      Thread.onSpinWait();
    }
  }
}
