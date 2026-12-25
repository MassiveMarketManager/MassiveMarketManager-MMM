package com.massivemarketmanager.backend.auth;

import static com.massivemarketmanager.backend.auth.SessionRepository.LIVE;
import static com.massivemarketmanager.backend.auth.SessionRepository.OPEN;

import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.Optional;

@Repository
public interface RefreshTokenRepository extends JpaRepository<RefreshToken, Long> {

  /**
   * Uses the token up, if it still can be exchanged (otherwise 0 rows). One conditional statement: of
   * several simultaneous requests with the same token only one gets 1.
   */
  @Modifying
  @Query("update RefreshToken t set t.exchangedAt = :now "
      + "where t.tokenHash = :tokenHash and t.exchangedAt is null and t.expiresAt > :now "
      + "and exists (select s.id from Session s join s.user u "
      + "where s = t.session and u.accountStatus = ACTIVE and " + LIVE + ")")
  int exchange(@Param("tokenHash") String tokenHash, @Param("now") Instant now,
      @Param("activeSince") Instant activeSince);

  /** The session of a token, with the user loaded: used outside a transaction (open-in-view is off). */
  @Query("select s from RefreshToken t join t.session s join fetch s.user where t.tokenHash = :tokenHash")
  Optional<Session> findSession(@Param("tokenHash") String tokenHash);

  /**
   * When the token was exchanged. Empty if it was not, if it is unknown, and if its session is not live
   * or the account not active: such a token is only refused.
   */
  @Query("select t.exchangedAt from RefreshToken t join t.session s join s.user u "
      + "where t.tokenHash = :tokenHash and t.exchangedAt is not null and u.accountStatus = ACTIVE and " + LIVE)
  Optional<Instant> findExchangedAt(@Param("tokenHash") String tokenHash, @Param("now") Instant now,
      @Param("activeSince") Instant activeSince);

  /** The user of the token's session if that is open, whether the token was exchanged or not. */
  @Query("select s.user.id from RefreshToken t join t.session s where t.tokenHash = :tokenHash and " + OPEN)
  Optional<Long> findUserOfOpenSession(@Param("tokenHash") String tokenHash, @Param("now") Instant now);
}
