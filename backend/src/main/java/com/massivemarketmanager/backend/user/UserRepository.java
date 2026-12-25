package com.massivemarketmanager.backend.user;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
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

    /**
     * Before all sessions of a user are ended. Locks the row until the transaction ends, against
     * {@link #lockForSignIn} and other changes of the account. Not FOR UPDATE: that would also wait
     * for every row that is being added with a foreign key to this user.
     */
    @Query(value = "select u.id from users u where u.id = :id for no key update", nativeQuery = true)
    Optional<Long> lockById(@Param("id") Long id);

    /**
     * Before a session is started: the same lock, but only if the account is active and its password
     * hash still the one that was checked. After waiting for another transaction, PostgreSQL compares
     * with what that one has committed.
     */
    @Query(value = """
        select u.id from users u
        where u.id = :id and u.password_hash = :checkedHash and u.account_status = 'ACTIVE'
        for no key update""", nativeQuery = true)
    Optional<Long> lockForSignIn(@Param("id") Long id, @Param("checkedHash") String checkedHash);

    /**
     * Clean-up, step 1: the next account after {@code afterId} that was never confirmed, was created
     * before {@code before} (users.created_at has no time zone, see UserEntityListener) and has no
     * sign-up link left. Locks the row until the transaction ends; a row in use (sign-up,
     * confirmation) is skipped, not waited for. An account with a password or a wallet was used at
     * some point: it is never selected, whatever its status says.
     */
    @Query(value = """
        select u.id from users u
        where u.id > :afterId and u.account_status = 'PENDING' and u.created_at < :before
          and u.password_hash is null and u.enc_private_wallet is null and u.pub_wallet_key is null
          and not exists (select 1 from email_verification_tokens t where t.user_id = u.id)
        order by u.id limit 1
        for update of u skip locked""", nativeQuery = true)
    Optional<Long> lockNextUnconfirmed(@Param("afterId") long afterId, @Param("before") LocalDateTime before);

    /**
     * Clean-up, step 2, for the row locked by {@link #lockNextUnconfirmed}. Links are checked again in a
     * statement of its own: step 1 does not see a link that a sign-up committed just before the row
     * was locked. From the lock on, no link can be added (its foreign key needs the row).
     * Deliberately plain SQL: a JPQL delete would first empty the collection tables of the account,
     * whereas here any reference that should not exist makes the statement fail.
     */
    @Modifying
    @Query(value = """
        delete from users u where u.id = :id
          and not exists (select 1 from email_verification_tokens t where t.user_id = u.id)""", nativeQuery = true)
    int deleteWithoutLinks(@Param("id") Long id);

    /** Replaces the hash only if it is still {@code oldHash}; returns the number of rows changed. */
    @Modifying
    @Query("update User u set u.passwordHash = :newHash where u.id = :id and u.passwordHash = :oldHash")
    int replacePasswordHash(@Param("id") Long id, @Param("oldHash") String oldHash, @Param("newHash") String newHash);
}
