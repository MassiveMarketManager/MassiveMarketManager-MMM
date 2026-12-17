package com.massivemarketmanager.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.massivemarketmanager.backend.user.User;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jpa.test.autoconfigure.TestEntityManager;

@DataJpaTest
class EmailVerificationTokenRepositoryTest {

  @Autowired
  private TestEntityManager entityManager;
  @Autowired
  private EmailVerificationTokenRepository underTest;

  private static final Instant NOW = Instant.now().truncatedTo(ChronoUnit.MILLIS);

  @Test
  void shouldReturnEmailVerificationTokenWhenFoundByToken() {
    var testUser = entityManager.persist(User.builder()
        .email("test@email.de")
        .passwordHash("passwordHash")
        .build());
    var savedToken = entityManager.persist(
        EmailVerificationToken.builder()
            .tokenHash("token")
            .passwordHash("hash")
            .user(testUser)
            .expiresAt(NOW.plusSeconds(360))
            .build()
    );
    entityManager.flush();
    entityManager.clear();

    var foundToken = underTest.findByTokenHash(savedToken.getTokenHash());
    assertThat(foundToken).isPresent();
    assertThat(foundToken.get())
        .usingRecursiveComparison()
        .ignoringFields("user")
        .isEqualTo(savedToken);
    assertThat(foundToken.get().getUser().getId()).isEqualTo(testUser.getId());
  }

  @Test
  void shouldReturnEmptyOptionalWhenTokenNotFound() {
    var testUser = entityManager.persist(User.builder()
        .email("test2@email.de")
        .passwordHash("passwordHash2")
        .build());
    entityManager.persist(
        EmailVerificationToken.builder()
            .tokenHash("token2")
            .passwordHash("hash")
            .user(testUser)
            .expiresAt(NOW.plusSeconds(360))
            .build()
    );
    entityManager.flush();
    entityManager.clear();

    var foundToken = underTest.findByTokenHash("token1");
    assertThat(foundToken).isEmpty();
  }

  // ----- the attempt queries must only ever touch the given user's tokens -----

  private User user(String email) {
    return entityManager.persist(User.builder().email(email).passwordHash("unusable").build());
  }

  private EmailVerificationToken token(User user, String hash, Instant expiresAt, boolean used) {
    return entityManager.persist(EmailVerificationToken.builder()
        .tokenHash(hash).passwordHash("attempt").user(user).expiresAt(expiresAt).used(used).build());
  }

  /** Re-reads after bulk JPQL statements, which bypass the persistence context. */
  private void flushAndClear() {
    entityManager.flush();
    entityManager.clear();
  }

  @Test
  void countLiveCountsOnlyUnusedUnexpiredTokensOfThatUser() {
    var alice = user("alice@example.com");
    var bob = user("bob@example.com");
    token(alice, "a-live-1", NOW.plusSeconds(600), false);
    token(alice, "a-live-2", NOW.plusSeconds(600), false);
    token(alice, "a-used", NOW.plusSeconds(600), true);
    token(alice, "a-expired", NOW.minusSeconds(1), false);
    token(bob, "b-live", NOW.plusSeconds(600), false);
    flushAndClear();

    assertThat(underTest.countLive(alice, NOW)).isEqualTo(2);
    assertThat(underTest.countLive(bob, NOW)).isEqualTo(1);
  }

  @Test
  void deleteOtherAttemptsKeepsTheGivenTokenAndLeavesOtherUsersAlone() {
    var alice = user("alice@example.com");
    var bob = user("bob@example.com");
    var keep = token(alice, "a-keep", NOW.plusSeconds(600), true);
    token(alice, "a-other-1", NOW.plusSeconds(600), false);
    token(alice, "a-other-2", NOW.minusSeconds(1), false);
    token(bob, "b-1", NOW.plusSeconds(600), false);
    token(bob, "b-2", NOW.plusSeconds(600), false);
    flushAndClear();

    int deleted = underTest.deleteOtherAttempts(alice, keep.getId());
    flushAndClear();

    assertThat(deleted).isEqualTo(2);
    assertThat(underTest.findAll()).extracting(EmailVerificationToken::getTokenHash)
        .containsExactlyInAnyOrder("a-keep", "b-1", "b-2");
  }

  @Test
  void deleteExpiredKeepsUnexpiredTokensOfEveryUser() {
    var alice = user("alice@example.com");
    var bob = user("bob@example.com");
    token(alice, "a-expired", NOW.minusSeconds(1), false);
    token(alice, "a-live", NOW.plusSeconds(600), false);
    token(bob, "b-expired-used", NOW.minusSeconds(60), true);
    token(bob, "b-live", NOW.plusSeconds(1), false);
    flushAndClear();

    int deleted = underTest.deleteExpired(NOW);
    flushAndClear();

    assertThat(deleted).isEqualTo(2);
    assertThat(underTest.findAll()).extracting(EmailVerificationToken::getTokenHash)
        .containsExactlyInAnyOrder("a-live", "b-live");
  }
}
