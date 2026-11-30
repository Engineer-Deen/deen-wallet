package com.glr.deenwallet.auth;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.Optional;

/** Stores PIN reset challenges (email OTP, then a one-time reset token). */
@Repository
public interface PinResetChallengeRepository extends JpaRepository<PinResetChallenge, java.util.UUID> {

    Optional<PinResetChallenge> findTopByEmailOrderByCreatedAtDesc(String email);

    /** Locks the latest challenge whose OTP is unused so it can be verified only once. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<PinResetChallenge> findTopByEmailAndOtpUsedFalseOrderByCreatedAtDesc(String email);

    /** Locks the challenge for an unused reset token so the token can be redeemed only once. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<PinResetChallenge> findByResetTokenHashAndResetTokenUsedAtIsNull(String resetTokenHash);

    /** Counts recent requests for an email, used to rate-limit PIN reset requests. */
    long countByEmailAndCreatedAtAfter(String email, Instant createdAt);

    /** Marks every open challenge for the email as used, so only the newest request can succeed. */
    @Modifying
    @Query("""
            update PinResetChallenge p
               set p.otpUsed = true,
                   p.resetTokenUsedAt = :now
             where p.email = :email
               and p.resetTokenUsedAt is null
            """)
    int invalidateActiveChallenges(
            @Param("email") String email,
            @Param("now") Instant now
    );
}
