package com.massivemarketmanager.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;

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
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/** Deletion of accounts that were never confirmed: what goes, what must stay, and the races with sign-up. */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import({AuthService.class, VerificationService.class, PasswordBlocklist.class, AuthMailOutbox.class, AuthMailWorker.class,
    UserMapperImpl.class, PasswordConfig.class, TimeConfig.class, LimitConfig.class, Limiter.class, SignInGuard.class,
    KnownDevices.class, PublicSignUp.class})
@TestPropertySource(properties = {"security.jwt.secret=dGhlIHNlY3JldCBvZiB0aGUgdGVzdHMsIDMyIGJ5dGVzIQ==",
    "app.auth.public-sign-up=open"})
@ExtendWith(OutputCaptureExtension.class)
class UnconfirmedAccountsPostgresTest extends PostgresTestDatabase {

  private static final Duration OLD = Duration.ofDays(3).plusMinutes(10);
  private static final Duration NOT_YET = Duration.ofDays(3).minusMinutes(10);

  @Autowired AuthService authService;
  @Autowired VerificationService verificationService;
  @Autowired AuthMailWorker worker;
  @Autowired UserRepository users;
  @Autowired TransactionTemplate transactions;
  @Autowired JdbcTemplate jdbc;

  @MockitoBean MailService mail;
  @MockitoBean PwnedPasswords pwned; // no network in tests
  @MockitoBean TokenService tokenService;

  /** The database is shared with other test classes; what they left behind must not count here. */
  @BeforeEach
  void nothingElseIsDue() {
    verificationService.deleteUnconfirmedAccounts();
  }

  private static String address() {
    return "unconfirmed-" + System.nanoTime() + "@example.com";
  }

  /** An account as sign-up leaves it, created {@code age} ago, its link already cleaned up. */
  private Long account(String email, Duration age) {
    authService.register(new SignUpRequestDto(email));
    Long id = users.findByEmail(email).orElseThrow().getId();
    jdbc.update("delete from email_verification_tokens where user_id = ?", id);
    age(id, age);
    return id;
  }

  private void age(Long id, Duration age) {
    jdbc.update("update users set created_at = ? where id = ?", LocalDateTime.now().minus(age), id);
  }

  private long links(Long id) {
    return jdbc.queryForObject("select count(*) from email_verification_tokens where user_id = ?", Long.class, id);
  }

  @Test
  void anUnconfirmedAccountIsDeletedAfterThreeDaysAndNotEarlier(CapturedOutput output) {
    String email = address();
    Long old = account(email, OLD);
    Long young = account(address(), NOT_YET);

    verificationService.deleteUnconfirmedAccounts();

    assertThat(users.existsById(old)).isFalse();
    assertThat(users.existsById(young)).isTrue();
    assertThat(output.getAll()).contains("Deleted 1 accounts that were never confirmed").doesNotContain(email);
  }

  @ParameterizedTest
  @EnumSource(value = AccountStatus.class, names = "PENDING", mode = EnumSource.Mode.EXCLUDE)
  void everyOtherStatusStays(AccountStatus status) {
    Long id = account(address(), OLD);
    jdbc.update("update users set account_status = ? where id = ?", status.name(), id);

    verificationService.deleteUnconfirmedAccounts();

    assertThat(users.existsById(id)).isTrue();
  }

  /** E.g. an account set back to PENDING by hand: it was in use, and a wallet key would be lost for good. */
  @ParameterizedTest
  @ValueSource(strings = {"password_hash", "enc_private_wallet", "pub_wallet_key"})
  void anAccountWithAPasswordOrAWalletStays(String column) {
    Long id = account(address(), OLD);
    jdbc.update("update users set " + column + " = ? where id = ?", "x" + System.nanoTime(), id);

    verificationService.deleteUnconfirmedAccounts();

    assertThat(users.existsById(id)).isTrue();
  }

  /** Signed up again on the third day: the new link must work although the account is old. */
  @Test
  void anOldAccountWithANewLinkStaysAndCanBeConfirmed() throws Exception {
    String email = address();
    Long id = account(email, OLD);
    authService.register(new SignUpRequestDto(email));

    verificationService.deleteUnconfirmedAccounts();

    for (int i = 0; i < 20; i++) {
      worker.sendDue();
    }
    var token = ArgumentCaptor.forClass(String.class);
    verify(mail).sendEmailVerification(eq(email), token.capture());
    verificationService.verify(token.getValue(), email, "vier Birnen im Schnee");
    assertThat(users.findById(id).orElseThrow().getAccountStatus()).isEqualTo(AccountStatus.ACTIVE);
  }

  @Test
  void onlyAccountsWithoutLinksAreSelectedOneAfterTheOther() {
    String withLink = address();
    account(withLink, OLD);
    authService.register(new SignUpRequestDto(withLink));
    Long second = account(address(), OLD);
    Long third = account(address(), OLD);
    var before = LocalDateTime.now().minusDays(3);

    transactions.executeWithoutResult(s -> {
      assertThat(users.lockNextUnconfirmed(0, before)).contains(second);
      assertThat(users.lockNextUnconfirmed(second, before)).contains(third);
      assertThat(users.lockNextUnconfirmed(third, before)).isEmpty();
    });
  }

  /** The link was committed after step 1 had looked for links but before it locked the row. */
  @Test
  void aLinkAddedBetweenTheTwoStepsSavesTheAccount() {
    String email = address();
    Long id = account(email, OLD);
    authService.register(new SignUpRequestDto(email));

    int deleted = transactions.execute(s -> users.deleteWithoutLinks(id));

    assertThat(deleted).isZero();
    assertThat(users.existsById(id)).isTrue();
    assertThat(links(id)).isEqualTo(1);
  }

  /** Nothing is removed silently, and one such account does not keep the others from being deleted. */
  @Test
  void anAccountWithOtherDataStaysAndIsReportedAndTheOthersAreDeleted(CapturedOutput output) {
    String email = address();
    Long before = account(address(), OLD);
    Long id = account(email, OLD);
    Long after = account(address(), OLD);
    jdbc.update("insert into user_strategies (user_id, strategy_id) values (?, 1)", id);
    try {
      verificationService.deleteUnconfirmedAccounts();

      assertThat(users.existsById(before)).isFalse();
      assertThat(users.existsById(id)).isTrue();
      assertThat(users.existsById(after)).isFalse();
      assertThat(jdbc.queryForObject("select count(*) from user_strategies where user_id = ?", Long.class, id)).isEqualTo(1);
      assertThat(output.getAll()).contains("Unconfirmed account " + id + " was not deleted")
          .contains("Deleted 2 accounts that were never confirmed").doesNotContain(email);
    } finally {
      jdbc.update("delete from user_strategies where user_id = ?", id);
    }
  }

  @Test
  void aSignUpInProgressIsSkippedWithoutWaiting() throws Exception {
    String email = address();
    Long id = account(email, OLD);
    CountDownLatch signedUp = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<?> signUp = pool.submit(() -> transactions.executeWithoutResult(s -> {
        authService.register(new SignUpRequestDto(email)); // joins this transaction: not committed yet
        signedUp.countDown();
        await(release);
      }));
      assertThat(signedUp.await(10, TimeUnit.SECONDS)).isTrue();

      pool.submit(() -> verificationService.deleteUnconfirmedAccounts()).get(5, TimeUnit.SECONDS);

      release.countDown();
      signUp.get(10, TimeUnit.SECONDS);
    } finally {
      release.countDown();
      pool.shutdownNow();
    }
    assertThat(users.existsById(id)).isTrue();
    assertThat(links(id)).isEqualTo(1);
  }

  /** The other order: the sign-up arrives while the account is being deleted, and simply starts over. */
  @Test
  void aSignUpDuringTheDeletionCreatesANewAccount(CapturedOutput output) throws Exception {
    String email = address();
    Long id = account(email, OLD);
    ExecutorService pool = Executors.newSingleThreadExecutor();
    try {
      Future<?> signUp = transactions.execute(s -> {
        verificationService.deleteUnconfirmedAccounts(); // joins this transaction: not committed yet
        Future<?> waiting = pool.submit(() -> authService.register(new SignUpRequestDto(email)));
        waitUntilBlocked();
        return waiting;
      });
      signUp.get(10, TimeUnit.SECONDS);
    } finally {
      pool.shutdownNow();
    }
    var fresh = users.findByEmail(email).orElseThrow();
    assertThat(fresh.getId()).isNotEqualTo(id);
    assertThat(fresh.getAccountStatus()).isEqualTo(AccountStatus.PENDING);
    assertThat(links(fresh.getId())).isEqualTo(1);
    assertThat(output.getAll()).doesNotContain(email);
  }

  private void waitUntilBlocked() {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (jdbc.queryForObject("select count(*) from pg_stat_activity where datname = current_database() "
        + "and wait_event_type = 'Lock'", Long.class) == 0) {
      assertThat(System.nanoTime()).as("the sign-up never waited for the row").isLessThan(deadline);
      Thread.onSpinWait();
    }
  }

  private static void await(CountDownLatch latch) {
    try {
      latch.await(30, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
