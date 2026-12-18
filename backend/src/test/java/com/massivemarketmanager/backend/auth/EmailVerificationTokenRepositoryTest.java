package com.massivemarketmanager.backend.auth;

import static com.massivemarketmanager.backend.auth.TokenPurpose.PASSWORD_RESET;
import static com.massivemarketmanager.backend.auth.TokenPurpose.SIGN_UP;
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

  private User user(String email) {
    return entityManager.persist(User.builder().email(email).build());
  }

  private EmailVerificationToken token(User user, String hash, TokenPurpose purpose, Instant createdAt,
      Instant expiresAt, boolean used) {
    return entityManager.persist(EmailVerificationToken.builder()
        .tokenHash(hash).purpose(purpose).user(user).createdAt(createdAt).expiresAt(expiresAt)
        .used(used).build());
  }

  private EmailVerificationToken live(User user, String hash) {
    return token(user, hash, SIGN_UP, NOW, NOW.plusSeconds(600), false);
  }

  /** Re-reads after bulk JPQL statements, which bypass the persistence context. */
  private void flushAndClear() {
    entityManager.flush();
    entityManager.clear();
  }

  @Test
  void findsATokenByItsDigestWithTheUserLoaded() {
    var alice = user("alice@example.com");
    live(alice, "digest");
    flushAndClear();

    var found = underTest.findByTokenHashWithUser("digest").orElseThrow();
    flushAndClear(); // the user must be usable outside the persistence context (open-in-view is off)

    assertThat(found.getUser().getEmail()).isEqualTo("alice@example.com");
    assertThat(underTest.findByTokenHashWithUser("other")).isEmpty();
  }

  // ----- the queries must only ever touch the given user's tokens of the given purpose -----

  @Test
  void countLiveCountsOnlyUnusedUnexpiredTokensOfThatUserAndPurpose() {
    var alice = user("alice@example.com");
    var bob = user("bob@example.com");
    live(alice, "a-live-1");
    live(alice, "a-live-2");
    token(alice, "a-used", SIGN_UP, NOW, NOW.plusSeconds(600), true);
    token(alice, "a-expired", SIGN_UP, NOW, NOW.minusSeconds(1), false);
    token(alice, "a-reset", PASSWORD_RESET, NOW, NOW.plusSeconds(600), false);
    live(bob, "b-live");
    flushAndClear();

    assertThat(underTest.countLive(alice, SIGN_UP, NOW)).isEqualTo(2);
    assertThat(underTest.countLive(alice, PASSWORD_RESET, NOW)).isEqualTo(1);
    assertThat(underTest.countLive(bob, SIGN_UP, NOW)).isEqualTo(1);
  }

  @Test
  void countCreatedSinceCountsOnlyThatUserAndPurposeInTheWindow() {
    var alice = user("alice@example.com");
    var bob = user("bob@example.com");
    token(alice, "a-today-1", SIGN_UP, NOW.minusSeconds(3600), NOW.minusSeconds(1), true);
    token(alice, "a-today-2", SIGN_UP, NOW, NOW.plusSeconds(600), false);
    token(alice, "a-yesterday", SIGN_UP, NOW.minusSeconds(25 * 3600), NOW.minusSeconds(24 * 3600), false);
    token(alice, "a-reset", PASSWORD_RESET, NOW, NOW.plusSeconds(600), false);
    live(bob, "b-today");
    flushAndClear();

    assertThat(underTest.countCreatedSince(alice, SIGN_UP, NOW.minusSeconds(24 * 3600))).isEqualTo(2);
    assertThat(underTest.countCreatedSince(bob, SIGN_UP, NOW.minusSeconds(24 * 3600))).isEqualTo(1);
  }

  @Test
  void voidOtherTokensKeepsTheGivenOneAndLeavesOtherUsersAndPurposesAlone() {
    var alice = user("alice@example.com");
    var bob = user("bob@example.com");
    var keep = live(alice, "a-keep");
    live(alice, "a-other-1");
    live(alice, "a-other-2");
    token(alice, "a-reset", PASSWORD_RESET, NOW, NOW.plusSeconds(600), false);
    live(bob, "b-1");
    flushAndClear();

    int voided = underTest.voidOtherTokens(alice, SIGN_UP, keep.getId(), NOW);
    flushAndClear();

    assertThat(voided).isEqualTo(2);
    assertThat(underTest.findAll())
        .filteredOn(EmailVerificationToken::isUsed)
        .extracting(EmailVerificationToken::getTokenHash)
        .containsExactlyInAnyOrder("a-other-1", "a-other-2");
    assertThat(underTest.findAll()).hasSize(5); // kept, so an old link can say "already confirmed"
  }

  @Test
  void deleteCreatedBeforeRemovesOnlyOldTokensOfEveryUser() {
    var alice = user("alice@example.com");
    var bob = user("bob@example.com");
    token(alice, "a-old", SIGN_UP, NOW.minusSeconds(25 * 3600), NOW.minusSeconds(24 * 3600), true);
    live(alice, "a-new");
    token(bob, "b-old", PASSWORD_RESET, NOW.minusSeconds(30 * 3600), NOW.minusSeconds(29 * 3600), false);
    live(bob, "b-new");
    flushAndClear();

    int deleted = underTest.deleteCreatedBefore(NOW.minusSeconds(24 * 3600));
    flushAndClear();

    assertThat(deleted).isEqualTo(2);
    assertThat(underTest.findAll()).extracting(EmailVerificationToken::getTokenHash)
        .containsExactlyInAnyOrder("a-new", "b-new");
  }
}
