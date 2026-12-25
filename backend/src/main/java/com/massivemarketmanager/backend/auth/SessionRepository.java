package com.massivemarketmanager.backend.auth;

import com.massivemarketmanager.backend.user.CurrentUser;
import java.time.Instant;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface SessionRepository extends JpaRepository<Session, Long> {

  /** For a {@code Session s}: not ended, and its maximum lifetime not over. Enough for signing out. */
  String OPEN = "s.endedAt is null and s.expiresAt > :now";

  /**
   * The only definition of a live session, for a {@code Session s}: open, and active recently enough.
   * {@code activeSince} is {@code now} minus the longest inactivity.
   */
  String LIVE = OPEN + " and s.lastActivityAt > :activeSince";

  /** Checked for every request with an access token: one query, and only the fields that are needed. */
  @Query("select new com.massivemarketmanager.backend.user.CurrentUser(u.id, u.role, s.id) "
      + "from Session s join s.user u "
      + "where s.id = :sessionId and u.id = :userId and u.accountStatus = ACTIVE and " + LIVE)
  Optional<CurrentUser> findSignedIn(@Param("userId") long userId, @Param("sessionId") long sessionId,
      @Param("now") Instant now, @Param("activeSince") Instant activeSince);

  /**
   * Records activity in the session of a token, if the session is live (otherwise 0 rows). Never takes
   * back activity that is already known: a second tab may report an older one.
   */
  @Modifying
  @Query("update Session s set s.lastActivityAt = greatest(s.lastActivityAt, :activeAt) "
      + "where s.id = (select t.session.id from RefreshToken t where t.tokenHash = :tokenHash) and " + LIVE)
  int recordActivity(@Param("tokenHash") String tokenHash, @Param("activeAt") Instant activeAt,
      @Param("now") Instant now, @Param("activeSince") Instant activeSince);

  /** Only for a caller that holds the lock on the user row, see TokenService.endAllSessions. */
  @Modifying
  @Query("update Session s set s.endedAt = :now where s.user.id = :userId and " + OPEN)
  int endAll(@Param("userId") Long userId, @Param("now") Instant now);

  /** Periodic clean-up; the tokens go with their session (ON DELETE CASCADE). */
  @Modifying
  @Query("delete from Session s where s.expiresAt < :before")
  int deleteExpiredBefore(@Param("before") Instant before);
}
