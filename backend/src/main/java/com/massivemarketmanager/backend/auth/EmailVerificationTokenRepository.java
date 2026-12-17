package com.massivemarketmanager.backend.auth;

import com.massivemarketmanager.backend.user.User;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Optional;

public interface EmailVerificationTokenRepository extends JpaRepository<EmailVerificationToken, Long> {

  Optional<EmailVerificationToken> findByTokenHash(String tokenHash);

  /** Unused, unexpired attempts of a user. */
  @Query("select count(t) from EmailVerificationToken t "
      + "where t.user = :user and t.used = false and t.expiresAt > :now")
  long countLive(@Param("user") User user, @Param("now") Instant now);

  /** After a successful verification: every other attempt of the user is void. */
  @Modifying
  @Query("delete from EmailVerificationToken t where t.user = :user and t.id <> :keepId")
  int deleteOtherAttempts(@Param("user") User user, @Param("keepId") Long keepId);

  /** Periodic cleanup of expired tokens (not on the sign-up path). */
  @Modifying
  @Query("delete from EmailVerificationToken t where t.expiresAt < :now")
  int deleteExpired(@Param("now") Instant now);
}
