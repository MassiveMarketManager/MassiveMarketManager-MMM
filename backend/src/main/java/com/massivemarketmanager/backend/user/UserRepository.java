package com.massivemarketmanager.backend.user;

import jakarta.persistence.LockModeType;
import jakarta.persistence.QueryHint;
import org.springframework.data.jpa.repository.QueryHints;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Optional;

@Repository
public interface UserRepository extends JpaRepository<User, Long> {
    Optional<User> findByEmail(String email);

    /**
     * Locks the row until the transaction ends, without waiting (NOWAIT): if another transaction
     * holds it, this fails at once with a PessimisticLockingFailureException. Sign-up uses it so
     * that requests for one address never queue up behind each other (queueing would make their
     * response times depend on the account's state).
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @QueryHints(@QueryHint(name = "jakarta.persistence.lock.timeout", value = "0"))
    @Query("select u from User u where u.email = :email")
    Optional<User> findByEmailForUpdateNoWait(@Param("email") String email);

    /** Locks the row until the transaction ends. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select u from User u where u.id = :id")
    Optional<User> findByIdForUpdate(@Param("id") Long id);
    boolean existsByEmail(String email);
}
