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

  /**
   * Tokens of a user for one purpose that can still be used: unused, unexpired and below the limit
   * of wrong addresses. A token that hit the limit is dead and must not hold a slot, or a few typos
   * would block new links until it expires.
   */
  @Query("select count(t) from EmailVerificationToken t where t.user = :user and t.purpose = :purpose "
      + "and t.used = false and t.expiresAt > :now and t.failedChecks < :maxFailedChecks "
      + "and t.passwordLookups < :maxPasswordLookups")
  long countLive(@Param("user") User user, @Param("purpose") TokenPurpose purpose, @Param("now") Instant now,
      @Param("maxFailedChecks") int maxFailedChecks, @Param("maxPasswordLookups") int maxPasswordLookups);

  /** Counts one more password lookup, unless the limit is reached (then 0 rows). Atomic. */
  @Modifying
  @Query("update EmailVerificationToken t set t.passwordLookups = t.passwordLookups + 1 "
      + "where t.id = :id and t.passwordLookups < :max")
  int reservePasswordLookup(@Param("id") Long id, @Param("max") int max);

  /**
   * After a successful use: every other unused token of the user for the same purpose becomes
   * void. The rows are kept, so an older link can still say "already confirmed".
   */
  @Modifying
  @Query("update EmailVerificationToken t set t.used = true, t.usedAt = :now where t.user = :user "
      + "and t.purpose = :purpose and t.id <> :keepId and t.used = false")
  int voidOtherTokens(@Param("user") User user, @Param("purpose") TokenPurpose purpose,
      @Param("keepId") Long keepId, @Param("now") Instant now);

  /**
   * The mail with this token was sent: stores its digest and starts its lifetime, unless the link was
   * voided meanwhile (then 0 rows). One statement on purpose: writing the loaded entity back would
   * also restore the old {@code used} and so undo a revocation committed in between.
   */
  @Modifying
  @Query("update EmailVerificationToken t set t.tokenHash = :tokenHash, t.expiresAt = :expiresAt "
      + "where t.id = :id and t.used = false")
  int markSent(@Param("id") Long id, @Param("tokenHash") String tokenHash, @Param("expiresAt") Instant expiresAt);

  /**
   * Revocation: voids the unused tokens of the user for this purpose that work or still could. An
   * expired one counts as long as its mail is in the outbox: a worker that is sending it right now
   * would start its lifetime again.
   */
  @Modifying
  @Query("update EmailVerificationToken t set t.used = true, t.usedAt = :now where t.user = :user "
      + "and t.purpose = :purpose and t.used = false "
      + "and (t.expiresAt > :now or exists (select m.id from AuthMail m where m.token = t))")
  int voidOpenTokens(@Param("user") User user, @Param("purpose") TokenPurpose purpose, @Param("now") Instant now);

  /** Periodic clean-up: tokens older than the retention ("already confirmed" for older links). */
  @Modifying
  @Query("delete from EmailVerificationToken t where t.createdAt < :before")
  int deleteCreatedBefore(@Param("before") Instant before);
}
