package com.glr.deenwallet.user;

import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Database access for customers, admins and super admins (the role column tells them apart).
 * Most counters (PIN attempts, login failures, locks) are changed with single UPDATE statements so that
 * concurrent attempts cannot overwrite each other.
 */
public interface UserRepository extends JpaRepository<User, UUID> {

    Optional<User> findByEmail(String email);

    Optional<User> findByEmailAndRole(String email, String role);

    boolean existsByEmailAndRole(String email, String role);

    /** Loads the user with a row lock, for balance-sensitive or state-changing work that must not run twice at once. */
    @Transactional
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT u FROM User u WHERE u.id = :userId")
    Optional<User> findByIdForUpdate(@Param("userId") UUID userId);

    Optional<User> findByUsernameAndRole(String username, String role);

    Optional<User> findByUsernameAndRoleIn(String username, java.util.Collection<String> roles);

    /** A customer username only competes with other customers; an admin or super admin username only with other admins. */
    default Optional<User> findByUsernameInGroupOf(String username, String role) {
        return "USER".equals(role)
                ? findByUsernameAndRole(username, "USER")
                : findByUsernameAndRoleIn(username, java.util.List.of("ADMIN", "SUPER_ADMIN"));
    }

    Optional<User> findByPhone(String phone);

    Optional<User> findByPhoneAndRole(String phone, String role);

    boolean existsByPhoneAndRole(String phone, String role);

    Optional<User> findByAccountNumber(String accountNumber);

    boolean existsByEmail(String email);

    boolean existsByUsername(String username);

    boolean existsByPhone(String phone);

    boolean existsByAccountNumber(String accountNumber);

    List<User> findAllByOrderByCreatedAtDesc();

    /** Role filter and paging are done in SQL (uses idx_users_role_created_at). */
    List<User> findByRole(String role, Pageable pageable);

    /** Admin Users search: customers whose name, username, email, phone or account number contains the text (q is already lower-case; locate() has no wildcard characters, so _ and % in an email are matched as typed). */
    @Query("select u from User u where u.role = 'USER' and (locate(:q, lower(u.fullName)) > 0 or locate(:q, lower(u.username)) > 0 "
            + "or locate(:q, lower(u.email)) > 0 or locate(:q, u.phone) > 0 or locate(:q, u.accountNumber) > 0)")
    List<User> searchCustomers(@Param("q") String q, Pageable pageable);

    long countByEmailVerifiedTrue();

    long countByPhoneVerifiedTrue();

    long countByActiveTrue();

    long countByLockedTrue();

    /** Locks the account. Returns the number of rows changed. */
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE User u SET u.locked = true, u.lockedAt = :lockedAt, u.lockedBy = :lockedBy WHERE u.id = :userId")
    int lockUserFast(
            @Param("userId") UUID userId,
            @Param("lockedAt") Instant lockedAt,
            @Param("lockedBy") UUID lockedBy
    );

    /** Unlocks a locked account and clears every PIN and login failure counter. Returns 0 if it was not locked. */
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
        UPDATE User u SET
            u.locked = false,
            u.lockedAt = null,
            u.lockedBy = null,
            u.pinAttempts = 0,
            u.loginFailedAttempts = 0,
            u.loginLockedUntil = null,
            u.lastLoginFailedAt = null,
            u.adminRecoveryRequired = false,
            u.active = true
        WHERE u.id = :userId
          AND u.locked = true
        """)
    int unlockUserFast(@Param("userId") UUID userId);

    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE User u SET u.pinAttempts = 0 WHERE u.id = :userId")
    int resetPinAttempts(@Param("userId") UUID userId);

    /** Counts a wrong PIN. A customer is locked on the third failure; admins and super admins are never locked by PIN failures. */
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
        UPDATE User u SET
            u.pinAttempts = u.pinAttempts + 1,
            u.locked = CASE
                WHEN u.role IN ('ADMIN', 'SUPER_ADMIN') THEN u.locked
                WHEN u.pinAttempts + 1 >= 3 THEN true
                ELSE u.locked
            END,
            u.lockedAt = CASE
                WHEN u.role IN ('ADMIN', 'SUPER_ADMIN') THEN u.lockedAt
                WHEN u.pinAttempts + 1 >= 3 THEN :now
                ELSE u.lockedAt
            END
        WHERE u.id = :userId
          AND u.locked = false
        """)
    int recordFailedPinAttempt(
            @Param("userId") UUID userId,
            @Param("now") Instant now
    );

    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE User u SET u.pinAttempts = 0 WHERE u.id = :userId")
    int clearFailedPinAttempts(@Param("userId") UUID userId);

    /** Counts a failed login without applying any lock. */
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
        UPDATE User u
        SET
            u.loginFailedAttempts = u.loginFailedAttempts + 1,
            u.lastLoginFailedAt = :now
        WHERE u.id = :userId
        """)
    int incrementLoginFailures(
            @Param("userId") UUID userId,
            @Param("now") Instant now
    );

    /** Counts a failed customer login. The fifth failure sets a temporary lock until the given time. */
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
        UPDATE User u
        SET
            u.loginFailedAttempts = u.loginFailedAttempts + 1,
            u.lastLoginFailedAt = :now,
            u.loginLockedUntil = CASE
                WHEN u.loginFailedAttempts + 1 >= 5 THEN :lockedUntil
                ELSE u.loginLockedUntil
            END
        WHERE u.id = :userId
        """)
    int recordUserPasswordFailure(
            @Param("userId") UUID userId,
            @Param("now") Instant now,
            @Param("lockedUntil") Instant lockedUntil
    );

    /**
     * Counts a failed admin login. On the second failure an admin is locked and a super admin is marked as needing
     * recovery. Does nothing once two failures are already recorded (the WHERE clause), so it cannot count past 2.
     */
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
        UPDATE User u
        SET
            u.loginFailedAttempts = u.loginFailedAttempts + 1,
            u.lastLoginFailedAt = :now,
            u.locked = CASE
                WHEN u.role = 'ADMIN'
                     AND u.loginFailedAttempts + 1 >= 2
                THEN true
                ELSE u.locked
            END,
            u.lockedAt = CASE
                WHEN u.role = 'ADMIN'
                     AND u.loginFailedAttempts + 1 >= 2
                THEN :now
                ELSE u.lockedAt
            END,
            u.adminRecoveryRequired = CASE
                WHEN u.role = 'SUPER_ADMIN'
                     AND u.loginFailedAttempts + 1 >= 2
                THEN true
                ELSE u.adminRecoveryRequired
            END
        WHERE u.id = :userId
          AND u.role IN ('ADMIN', 'SUPER_ADMIN')
          AND u.loginFailedAttempts < 2
        """)
    int recordAdminPasswordFailure(
            @Param("userId") UUID userId,
            @Param("now") Instant now
    );

    /** Clears login failure state after a successful login. Does not change the locked flag. */
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
        UPDATE User u
        SET
            u.loginFailedAttempts = 0,
            u.loginLockedUntil = null,
            u.lastLoginFailedAt = null,
            u.adminRecoveryRequired = false
        WHERE u.id = :userId
        """)
    int clearLoginFailures(@Param("userId") UUID userId);

    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
        UPDATE User u
        SET
            u.loginFailedAttempts = :attempts,
            u.adminRecoveryRequired = :required
        WHERE u.id = :userId
        """)
    int setAdminRecoveryState(
            @Param("userId") UUID userId,
            @Param("attempts") int attempts,
            @Param("required") boolean required
    );

    /** Resets login failure state and, for an ADMIN only, also removes the lock. A super admin lock is left as it is. */
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
        UPDATE User u
        SET
            u.loginFailedAttempts = 0,
            u.loginLockedUntil = null,
            u.lastLoginFailedAt = null,
            u.adminRecoveryRequired = false,
            u.locked = CASE
                WHEN u.role = 'ADMIN' THEN false
                ELSE u.locked
            END,
            u.lockedAt = CASE
                WHEN u.role = 'ADMIN' THEN null
                ELSE u.lockedAt
            END,
            u.lockedBy = CASE
                WHEN u.role = 'ADMIN' THEN null
                ELSE u.lockedBy
            END
        WHERE u.id = :userId
        """)
    int resetLoginProtection(@Param("userId") UUID userId);
}