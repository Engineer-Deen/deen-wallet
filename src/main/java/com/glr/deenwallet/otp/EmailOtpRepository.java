package com.glr.deenwallet.otp;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/** Storage for email one-time codes (OTPs), including the nightly purge of old ones. */
public interface EmailOtpRepository extends JpaRepository<EmailOtp, UUID> {

    /** Latest unused code for an email. Row-locked so two requests cannot use the same code at once. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<EmailOtp> findTopByEmailAndUsedFalseOrderByCreatedAtDesc(String email);

    /** Number of codes created for this email since a time, used to limit how often codes can be requested. */
    long countByEmailAndCreatedAtAfter(String email, Instant after);

    /** OTPs expire after minutes; nothing needs them after a couple of days. */
    @Transactional
    @Modifying
    @Query("DELETE FROM EmailOtp o WHERE o.createdAt < :cutoff")
    int purgeOlderThan(@Param("cutoff") Instant cutoff);
}
