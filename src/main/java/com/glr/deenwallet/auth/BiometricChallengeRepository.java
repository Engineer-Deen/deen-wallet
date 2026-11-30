package com.glr.deenwallet.auth;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;

import java.util.Optional;
import java.util.UUID;

/** Stores one-time biometric login challenges. */
public interface BiometricChallengeRepository extends JpaRepository<BiometricChallenge, UUID> {
    /** Locks the unused challenge row so two requests cannot redeem the same challenge. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<BiometricChallenge> findByChallengeAndUsedFalse(String challenge);
}
