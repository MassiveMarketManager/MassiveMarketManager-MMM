package com.massivemarketmanager.backend.user;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Optional;

@Repository
public interface UserRepository extends JpaRepository<User, Long> {
    Optional<User> findByEmail(String email);

    /**
     * Sign-up lock for one address, held until the transaction ends (PostgreSQL advisory lock;
     * first key: lock space of sign-up, second: hash of the address). Returns false at once if
     * another transaction holds it: no waiting, no error, so nothing reaches the logs and no
     * request queues up, even for an address that has no row yet. Two addresses with the same
     * hash only make one of two simultaneous sign-ups do nothing.
     */
    @Query(value = "select pg_try_advisory_xact_lock(" + SIGN_UP_LOCK_SPACE + ", hashtext(:email))", nativeQuery = true)
    boolean tryLockSignUp(@Param("email") String email);

    /** First key of {@link #tryLockSignUp}; other advisory locks must use other values. */
    int SIGN_UP_LOCK_SPACE = 102;

    /** Locks the row until the transaction ends. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select u from User u where u.email = :email")
    Optional<User> findByEmailForUpdate(@Param("email") String email);

    /** Locks the row until the transaction ends. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select u from User u where u.id = :id")
    Optional<User> findByIdForUpdate(@Param("id") Long id);
    boolean existsByEmail(String email);

    /** Replaces the hash only if it is still {@code oldHash}; returns the number of rows changed. */
    @Modifying
    @Query("update User u set u.passwordHash = :newHash where u.id = :id and u.passwordHash = :oldHash")
    int replacePasswordHash(@Param("id") Long id, @Param("oldHash") String oldHash, @Param("newHash") String newHash);
}
