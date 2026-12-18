package com.massivemarketmanager.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.massivemarketmanager.backend.PostgresTestDatabase;
import com.massivemarketmanager.backend.auth.AuthMail.Kind;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.data.domain.Limit;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * {@link AuthMailRepository#lockDue}: which mails a worker claims, in which order, and that a row
 * claimed by another worker is skipped, not waited for. Each step runs in its own transaction, so
 * every read goes to the database.
 *
 * <p>The rows of this test are due at a time ten days in the past and queried at that time, so
 * rows of other tests in the shared database (due around the real "now") are never among them.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class AuthMailRepositoryPostgresTest extends PostgresTestDatabase {

  private static final Instant T0 = Instant.now().minus(Duration.ofDays(10)).truncatedTo(ChronoUnit.MILLIS);

  @Autowired AuthMailRepository outbox;
  @Autowired TransactionTemplate transactions;

  private final List<Long> created = new ArrayList<>();

  private Long mail(Kind kind, Instant due) {
    Long id = transactions.execute(s -> outbox.save(AuthMail.builder()
        .kind(kind).recipient("outbox-" + System.nanoTime() + "@example.com")
        .createdAt(T0.minus(Duration.ofHours(1))).nextAttemptAt(due).attempts(0).build()).getId());
    created.add(id);
    return id;
  }

  private List<Long> lockDue(Instant now, int limit) {
    return transactions.execute(s -> outbox.lockDue(now, Limit.of(limit)).stream().map(AuthMail::getId).toList());
  }

  @AfterEach
  void removeRows() {
    transactions.executeWithoutResult(s -> outbox.deleteAllById(created));
  }

  @Test
  void returnsOnlyDueMailsLinksBeforeNoticesOldestFirstWithinTheLimit() {
    Long notice = mail(Kind.SIGN_UP_NOTICE, T0.minusSeconds(300)); // due first, but sent last
    Long activated = mail(Kind.ACCOUNT_ACTIVATED, T0.minusSeconds(200));
    Long link = mail(Kind.SIGN_UP_LINK, T0.minusSeconds(100));
    Long linkDueNow = mail(Kind.SIGN_UP_LINK, T0);
    mail(Kind.SIGN_UP_LINK, T0.plusMillis(1)); // not due yet
    mail(Kind.SIGN_UP_NOTICE, T0.plusSeconds(60));

    assertThat(lockDue(T0, 10)).containsExactly(activated, link, linkDueNow, notice);
    assertThat(lockDue(T0, 2)).containsExactly(activated, link);
  }

  /** Two workers: the second gets the other rows at once and never the one the first holds. */
  @Test
  void aMailClaimedByAnotherWorkerIsSkippedNotWaitedFor() throws Exception {
    Long first = mail(Kind.SIGN_UP_LINK, T0.minusSeconds(30));
    Long second = mail(Kind.SIGN_UP_LINK, T0.minusSeconds(20));
    Long third = mail(Kind.ACCOUNT_ACTIVATED, T0.minusSeconds(10));

    CountDownLatch claimed = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<List<Long>> holder = pool.submit(() -> transactions.execute(s -> {
        List<Long> ids = outbox.lockDue(T0, Limit.of(1)).stream().map(AuthMail::getId).toList();
        claimed.countDown();
        try {
          release.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        return ids;
      }));
      assertThat(claimed.await(10, TimeUnit.SECONDS)).isTrue();

      List<Long> other = pool.submit(() -> lockDue(T0, 10)).get(5, TimeUnit.SECONDS); // would hang if it waited

      release.countDown();
      assertThat(holder.get(10, TimeUnit.SECONDS)).containsExactly(first);
      assertThat(other).containsExactly(second, third);
    } finally {
      release.countDown();
      pool.shutdownNow();
    }
  }
}
