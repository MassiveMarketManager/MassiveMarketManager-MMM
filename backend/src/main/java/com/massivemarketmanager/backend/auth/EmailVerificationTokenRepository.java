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

  /** With the user loaded: used outside a transaction (open-in-view is off). */
  @Query("select t from EmailVerificationToken t join fetch t.user where t.tokenHash = :tokenHash")
  Optional<EmailVerificationToken> findByTokenHashWithUser(@Param("tokenHash") String tokenHash);

  /** Unused, unexpired tokens of a user for one purpose. */
  @Query("select count(t) from EmailVerificationToken t where t.user = :user and t.purpose = :purpose "
      + "and t.used = false and t.expiresAt > :now")
  long countLive(@Param("user") User user, @Param("purpose") TokenPurpose purpose, @Param("now") Instant now);

  /** Tokens of a user for one purpose created since the given time (mails sent). */
  @Query("select count(t) from EmailVerificationToken t where t.user = :user and t.purpose = :purpose "
      + "and t.createdAt > :since")
  long countCreatedSince(@Param("user") User user, @Param("purpose") TokenPurpose purpose,
      @Param("since") Instant since);

  /**
   * After a successful use: every other unused token of the user for the same purpose becomes
   * void. The rows are kept, so an older link can still say "already confirmed".
   */
  @Modifying
  @Query("update EmailVerificationToken t set t.used = true, t.usedAt = :now where t.user = :user "
      + "and t.purpose = :purpose and t.id <> :keepId and t.used = false")
  int voidOtherTokens(@Param("user") User user, @Param("purpose") TokenPurpose purpose,
      @Param("keepId") Long keepId, @Param("now") Instant now);

  /** Periodic cleanup: tokens older than the retention, which the daily mail limit no longer needs. */
  @Modifying
  @Query("delete from EmailVerificationToken t where t.createdAt < :before")
  int deleteCreatedBefore(@Param("before") Instant before);
}
