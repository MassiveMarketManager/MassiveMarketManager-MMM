package com.massivemarketmanager.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.massivemarketmanager.backend.config.PasswordConfig;
import com.massivemarketmanager.backend.config.TimeConfig;
import com.massivemarketmanager.backend.user.AccountStatus;
import com.massivemarketmanager.backend.user.UserMapperImpl;
import com.massivemarketmanager.backend.user.UserRepository;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Races and locks of sign-up, confirmation and the mail outbox, on the PostgreSQL version and
 * schema of production (the real migrations; Hibernate only validates against them). H2 cannot
 * show any of this: it has no NOWAIT, no SKIP LOCKED and different locking.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import({AuthService.class, VerificationService.class, AuthMailOutbox.class, AuthMailWorker.class,
    UserMapperImpl.class, PasswordConfig.class, TimeConfig.class})
class AuthConcurrencyPostgresTest {

  /** The image of compose.yaml, pinned by digest. */
  private static final DockerImageName IMAGE = DockerImageName
      .parse("postgres:16.16-alpine3.25@sha256:38fc304aa5b136f221507ef048367b45c83eb46f171b72bb944de128966a79d6")
      .asCompatibleSubstituteFor("postgres");

  private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(IMAGE);

  static {
    POSTGRES.start();
    migrate();
  }

  /** Applies V1, V2, ... in version order, as Flyway would (afterMigrate only manages grants). */
  private static void migrate() {
    try (Connection c = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
        POSTGRES.getPassword())) {
      Resource[] scripts = new PathMatchingResourcePatternResolver().getResources("classpath:db/migration/V*__*.sql");
      Arrays.sort(scripts, Comparator.comparingInt(r -> Integer.parseInt(r.getFilename().substring(1, r.getFilename().indexOf("__")))));
      for (Resource script : scripts) {
        ScriptUtils.executeSqlScript(c, script);
      }
    } catch (Exception e) {
      throw new IllegalStateException("Applying the migrations failed", e);
    }
  }

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry registry) {
    registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
    registry.add("spring.datasource.username", POSTGRES::getUsername);
    registry.add("spring.datasource.password", POSTGRES::getPassword);
    registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate"); // entities must match the migrations
    registry.add("spring.jpa.show-sql", () -> "false");
    registry.add("spring.datasource.hikari.maximum-pool-size", () -> "40");
  }

  @AfterAll
  static void stop() {
    POSTGRES.stop();
  }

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

  private static String address(String prefix) {
    return prefix + "-" + System.nanoTime() + "@example.com";
  }

  /** Runs the tasks at the same moment on separate threads and returns their results. */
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

  /** Runs the outbox and returns the tokens of all sign-up mails sent to the address so far. */
  private List<String> sentLinks(String email, int expected) throws Exception {
    worker.sendDue();
    var token = ArgumentCaptor.forClass(String.class);
    verify(mail, times(expected)).sendEmailVerification(eq(email), token.capture());
    return token.getAllValues();
  }

  private long linksOf(String email) {
    Long id = users.findByEmail(email).orElseThrow().getId();
    return tokens.findAll().stream().filter(t -> t.getUser().getId().equals(id)).count();
  }

  /** "OK" or the error code, so outcomes of parallel calls can be counted. */
  private Callable<String> verifying(String token, String email, String password) {
    return () -> {
      try {
        verificationService.verify(token, email, password);
        return "OK";
      } catch (Exception e) {
        return e.getMessage();
      }
    };
  }

  /**
   * M3: while another transaction holds the account row, sign-up gives up at once (NOWAIT)
   * instead of queueing request threads and connections behind the lock.
   */
  @Test
  void signUpOnALockedAccountDoesNothingAndDoesNotWait() throws Exception {
    String email = address("locked");
    authService.register(new SignUpRequestDto(email));
    sentLinks(email, 1);
    Long id = users.findByEmail(email).orElseThrow().getId();

    CountDownLatch locked = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<?> holder = pool.submit(() -> transactions.executeWithoutResult(s -> {
        users.findByIdForUpdate(id).orElseThrow();
        locked.countDown();
        try {
          release.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }));
      assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();

      long started = System.nanoTime();
      pool.submit(() -> authService.register(new SignUpRequestDto(email))).get(5, TimeUnit.SECONDS);
      long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

      release.countDown();
      holder.get(10, TimeUnit.SECONDS);
      assertThat(millis).as("sign-up must not wait for the lock").isLessThan(2_000);
    } finally {
      release.countDown();
      pool.shutdownNow();
    }
    assertThat(linksOf(email)).isEqualTo(1);
    assertThat(outbox.findAll()).noneMatch(m -> m.getRecipient().equals(email));
  }

  @Test
  void concurrentSignUpsOfANewAddressCreateOneAccountAndAtMostTwoLinks() throws Exception {
    String email = address("race");
    List<Callable<Boolean>> tasks = new ArrayList<>();
    for (int i = 0; i < 30; i++) {
      tasks.add(() -> {
        authService.register(new SignUpRequestDto(email));
        return true;
      });
    }
    atOnce(tasks);

    assertThat(users.findAll()).filteredOn(u -> u.getEmail().equals(email)).hasSize(1);
    assertThat(linksOf(email)).isBetween(1L, (long) VerificationService.MAX_LIVE_LINKS);
    worker.sendDue();
    verify(mail, times((int) linksOf(email))).sendEmailVerification(eq(email), anyString());
  }

  /** B1/M2: parallel guesses of the address cannot get past the limit of five. */
  @Test
  void parallelWrongAddressGuessesAreCountedExactly() throws Exception {
    String email = address("leaked");
    authService.register(new SignUpRequestDto(email));
    String link = sentLinks(email, 1).get(0);

    List<Callable<String>> guesses = new ArrayList<>();
    for (int i = 0; i < 20; i++) {
      guesses.add(verifying(link, "guess" + i + "@example.com", "a password!!"));
    }
    List<String> outcomes = atOnce(guesses);

    assertThat(outcomes).filteredOn("INVALID_LINK_OR_EMAIL"::equals).hasSize(VerificationService.MAX_FAILED_CHECKS);
    assertThat(outcomes).filteredOn("INVALID_LINK"::equals).hasSize(20 - VerificationService.MAX_FAILED_CHECKS);
    assertThat(tokens.findByTokenHash(SecureTokens.sha256Hex(link)).orElseThrow().getFailedChecks())
        .isEqualTo(VerificationService.MAX_FAILED_CHECKS);
    assertThat(verifying(link, email, "a password!!").call()).isEqualTo("INVALID_LINK");
    assertThat(users.findByEmail(email).orElseThrow().getAccountStatus()).isEqualTo(AccountStatus.PENDING);
  }

  /** Two links of one account used at the same moment: one wins, its password is the one stored. */
  @Test
  void twoLinksUsedAtOnceActivateTheAccountOnce() throws Exception {
    String email = address("two-links");
    authService.register(new SignUpRequestDto(email));
    authService.register(new SignUpRequestDto(email));
    List<String> links = sentLinks(email, 2);

    List<String> outcomes = atOnce(List.of(
        verifying(links.get(0), email, "first password!"),
        verifying(links.get(1), email, "second password")));

    assertThat(outcomes).containsOnlyOnce("OK");
    assertThat(outcomes).filteredOn(o -> !o.equals("OK")).containsExactly("ALREADY_CONFIRMED");
    var user = users.findByEmail(email).orElseThrow();
    assertThat(user.getAccountStatus()).isEqualTo(AccountStatus.ACTIVE);
    String winner = outcomes.get(0).equals("OK") ? "first password!" : "second password";
    assertThat(encoder.matches(winner, user.getPasswordHash())).isTrue();
  }

  @Test
  void oneLinkUsedTwiceAtOnceWorksOnce() throws Exception {
    String email = address("same-link");
    authService.register(new SignUpRequestDto(email));
    String link = sentLinks(email, 1).get(0);

    List<Callable<String>> uses = new ArrayList<>();
    for (int i = 0; i < 5; i++) {
      uses.add(verifying(link, email, "password number " + i));
    }
    List<String> outcomes = atOnce(uses);

    assertThat(outcomes).containsOnlyOnce("OK");
    String winner = "password number " + outcomes.indexOf("OK");
    assertThat(encoder.matches(winner, users.findByEmail(email).orElseThrow().getPasswordHash())).isTrue();
  }

  /** Several outbox workers at once (e.g. two instances): every mail goes out exactly once. */
  @Test
  void parallelWorkersSendEveryMailOnce() throws Exception {
    List<String> emails = new ArrayList<>();
    for (int i = 0; i < 12; i++) {
      String email = address("outbox" + i);
      emails.add(email);
      authService.register(new SignUpRequestDto(email));
    }
    doAnswer(inv -> {
      Thread.sleep(30); // a slow SMTP server keeps the claims overlapping
      return null;
    }).when(mail).sendEmailVerification(anyString(), anyString());

    List<Callable<Boolean>> workers = new ArrayList<>();
    for (int i = 0; i < 4; i++) {
      workers.add(() -> {
        worker.sendDue();
        return true;
      });
    }
    atOnce(workers);
    worker.sendDue();

    for (String email : emails) {
      verify(mail, times(1)).sendEmailVerification(eq(email), anyString());
    }
    assertThat(outbox.findAll()).noneMatch(m -> emails.contains(m.getRecipient()));
    List<Long> ids = emails.stream().map(e -> users.findByEmail(e).orElseThrow().getId()).toList();
    assertThat(tokens.findAll()).filteredOn(t -> ids.contains(t.getUser().getId()))
        .hasSize(emails.size())
        .allMatch(t -> !t.isUsed() && t.getExpiresAt().isAfter(Instant.now()));
  }
}
