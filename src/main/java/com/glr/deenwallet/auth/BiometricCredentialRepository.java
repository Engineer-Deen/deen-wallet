package com.glr.deenwallet.auth;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Database access for a customer's registered biometric credentials (one per enrolled phone). */
public interface BiometricCredentialRepository extends JpaRepository<BiometricCredential, UUID> {
    Optional<BiometricCredential> findByCredentialIdAndRevokedFalse(String credentialId);
    Optional<BiometricCredential> findByCredentialId(String credentialId);
    List<BiometricCredential> findByUserIdAndRevokedFalseOrderByCreatedAtDesc(UUID userId);
    Optional<BiometricCredential> findByIdAndUserId(UUID id, UUID userId);

    // Counts one wrong proof. A new window starts when the previous one is older than windowStart. Done in one statement so parallel attempts are all counted.
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE BiometricCredential c SET "
            + "c.failedAttempts = CASE WHEN c.firstFailedAt IS NULL OR c.firstFailedAt < :windowStart THEN 1 ELSE c.failedAttempts + 1 END, "
            + "c.firstFailedAt = CASE WHEN c.firstFailedAt IS NULL OR c.firstFailedAt < :windowStart THEN :now ELSE c.firstFailedAt END "
            + "WHERE c.credentialId = :credentialId")
    int countFailure(@Param("credentialId") String credentialId, @Param("windowStart") java.time.Instant windowStart, @Param("now") java.time.Instant now);

    // Blocks the phone once the wrong proofs in the window reach the limit, and starts the count again.
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE BiometricCredential c SET c.blockedUntil = :until, c.failedAttempts = 0, c.firstFailedAt = null "
            + "WHERE c.credentialId = :credentialId AND c.failedAttempts >= :max")
    int blockIfTooMany(@Param("credentialId") String credentialId, @Param("max") int max, @Param("until") java.time.Instant until);

    // Used when a password is reset: every phone has to prove itself again.
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE BiometricCredential c SET c.revoked = true WHERE c.userId = :userId AND c.revoked = false")
    int revokeAllForUser(@Param("userId") UUID userId);
}
