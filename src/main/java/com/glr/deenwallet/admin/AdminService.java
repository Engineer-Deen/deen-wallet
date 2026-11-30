package com.glr.deenwallet.admin;

import com.glr.deenwallet.email.EmailService;
import com.glr.deenwallet.transaction.TransactionRepository;
import com.glr.deenwallet.user.User;
import com.glr.deenwallet.user.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.UUID;

/** Admin actions on customer accounts (activate, deactivate, lock, unlock, reset login protection) and the dashboard totals. */
@Slf4j
@Service
@RequiredArgsConstructor
public class AdminService {
    private final UserRepository userRepository;
    private final TransactionRepository transactionRepository;
    private final EmailService emailService;

    /** Activates or deactivates an account. Activating a locked account also clears the lock and all failed-attempt counters. */
    @Transactional
    public User toggleUserActive(UUID userId, boolean active) {
        User user = userRepository.findById(userId).orElseThrow(() -> new IllegalArgumentException("User not found"));
        boolean wasActive = user.isActive();
        boolean wasLocked = user.isLocked();
        user.setActive(active);
        if (active && wasLocked) {
            user.setLocked(false);
            user.setPinAttempts(0);
            user.setLockedAt(null);
            user.setLockedBy(null);
            user.setLoginFailedAttempts(0);
            user.setLoginLockedUntil(null);
            user.setLastLoginFailedAt(null);
            user.setAdminRecoveryRequired(false);
        }
        User saved = userRepository.save(user);
        if (active && !wasActive) emailService.sendAccountActivatedEmail(saved);
        else if (!active && wasActive) emailService.sendAccountDeactivatedEmail(saved);
        return saved;
    }

    /** Locks an account and emails the customer. The main super admin cannot be locked. */
    @Transactional
    public User lockUser(UUID userId) {
        User user = userRepository.findById(userId).orElseThrow(() -> new IllegalArgumentException("User not found"));
        if ("SUPER_ADMIN".equals(user.getRole()) && user.isMainAdmin()) throw new SecurityException("The main super admin cannot be locked.");
        userRepository.lockUserFast(userId, Instant.now(), null);
        User locked = userRepository.findById(userId).orElseThrow(() -> new IllegalArgumentException("User not found"));
        emailService.sendAccountLockedEmail(locked);
        return locked;
    }

    /** Unlocks an account and emails the customer. The main super admin cannot be unlocked. */
    @Transactional
    public User unlockUser(UUID userId) {
        User user = userRepository.findById(userId).orElseThrow(() -> new IllegalArgumentException("User not found"));
        if ("SUPER_ADMIN".equals(user.getRole()) && user.isMainAdmin()) throw new SecurityException("The main super admin cannot be locked or unlocked.");
        int changed = userRepository.unlockUserFast(userId);
        User unlocked = userRepository.findById(userId).orElseThrow(() -> new IllegalArgumentException("User not found"));
        if (changed > 0) {
            emailService.sendAccountActivatedEmail(unlocked);
        }
        return unlocked;
    }

    /** Clears the customer's login lockout and failed-attempt counters. Returns the user unchanged if nothing needed resetting. */
    @Transactional
    public User resetLoginProtection(UUID userId) {
        User target = userRepository.findById(userId)
                .orElseThrow(() -> new IllegalArgumentException("User not found"));

        int changed = userRepository.resetLoginProtection(userId);
        if (changed == 0) {
            return target;
        }
        return userRepository.findById(userId)
                .orElseThrow(() -> new IllegalArgumentException("User not found"));
    }

    // Dashboard stats are six full-table aggregates (count and sum). They are cached for 30 seconds
    // so repeated dashboard loads and auto-refresh do not rescan the tables each time.
    private static final long STATS_TTL_MS = 30_000;
    private volatile AdminStatsResponse cachedStats;
    private volatile long cachedStatsAtMs;

    /** Returns dashboard totals. The result may be up to 30 seconds old. */
    public AdminStatsResponse getStats() {
        long nowMs = System.currentTimeMillis();
        AdminStatsResponse cached = cachedStats;
        if (cached != null && nowMs - cachedStatsAtMs < STATS_TTL_MS) {
            return cached;
        }
        AdminStatsResponse fresh = computeStats();
        cachedStats = fresh;
        cachedStatsAtMs = nowMs;
        return fresh;
    }

    private AdminStatsResponse computeStats() {
        long totalUsers = userRepository.count();
        long verifiedUsers = userRepository.countByEmailVerifiedTrue();
        long totalTransactions = transactionRepository.count();
        long lockedUsers = userRepository.countByLockedTrue();
        long activeUsers = userRepository.countByActiveTrue();
        Long totalVolumeMinor = transactionRepository.sumAmountValue();
        // Transaction amounts are stored in minor units (100 = SLE 1.00).
        double totalVolume = totalVolumeMinor != null ? totalVolumeMinor / 100.0 : 0.0;
        return new AdminStatsResponse(totalUsers, verifiedUsers, totalTransactions, totalVolume, lockedUsers, activeUsers);
    }
}
