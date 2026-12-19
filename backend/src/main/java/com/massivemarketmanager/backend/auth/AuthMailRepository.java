package com.massivemarketmanager.backend.auth;

import jakarta.persistence.LockModeType;
import jakarta.persistence.QueryHint;
import java.time.Instant;
import java.util.List;
import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.QueryHints;
import org.springframework.data.repository.query.Param;

public interface AuthMailRepository extends JpaRepository<AuthMail, Long> {

  /**
   * Due mails, sign-up links and activation notices first, locked for the caller's transaction.
   * Rows locked by another worker are skipped (lock timeout -2 = SKIP LOCKED).
   */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @QueryHints(@QueryHint(name = "jakarta.persistence.lock.timeout", value = "-2"))
  @Query("select m from AuthMail m where m.nextAttemptAt <= :now "
      + "order by case m.kind when com.massivemarketmanager.backend.auth.AuthMail.Kind.SIGN_UP_NOTICE then 1 else 0 end, "
      + "m.nextAttemptAt")
  List<AuthMail> lockDue(@Param("now") Instant now, Limit limit);
}
