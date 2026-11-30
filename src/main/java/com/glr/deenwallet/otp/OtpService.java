package com.glr.deenwallet.otp;

import com.glr.deenwallet.email.EmailService;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.security.SecureRandom;
import java.util.Locale;
import java.util.Optional;

/**
 * Creates, emails and verifies one-time email codes. Codes are stored hashed, expire after a set time,
 * and are limited by a resend cooldown, a request cap per 15 minutes and 5 wrong attempts per code.
 */
@Service
@RequiredArgsConstructor
public class OtpService {
    private static final SecureRandom RANDOM = new SecureRandom();
    private final EmailOtpRepository repo;
    private final EmailService email;
    private final PasswordEncoder encoder;
    // A fixed set of locks shared by hashing the email address. Locks are never removed, so two requests
    // for the same address always meet on the same lock.
    private final Object[] emailLocks = java.util.stream.Stream.generate(Object::new).limit(256).toArray();

    private Object lockFor(String emailAddr) {
        return emailLocks[Math.floorMod(emailAddr.hashCode(), emailLocks.length)];
    }

    @Value("${app.otp.length:6}") int length;
    @Value("${app.otp.expiry-minutes:10}") int expiryMinutes;
    @Value("${app.otp.resend-cooldown-seconds:60}") int resendCooldownSeconds;

    /**
     * Sends a new code to the email address. Throws if the resend cooldown has not passed or too many
     * codes were requested recently. Calls for the same address are serialised with a per-address lock.
     */
    @Transactional
    public void generateAndSend(String rawEmail) {
        String emailAddr = rawEmail.trim().toLowerCase(Locale.ROOT);
        synchronized (lockFor(emailAddr)) {
            generateAndSendLocked(emailAddr);
        }
    }

    /**
     * Used when a registration is repeated (for example after a dropped connection). A code that was sent
     * moments ago is still valid, so that case is reported as success instead of the "please wait" error.
     * Any other problem (too many requests, mail failure) is still reported.
     *
     * @return true if a new code was sent, false if a recent code is already on its way
     */
    @Transactional
    public boolean sendUnlessRecent(String rawEmail) {
        String emailAddr = rawEmail.trim().toLowerCase(Locale.ROOT);
        synchronized (lockFor(emailAddr)) {
            Optional<EmailOtp> latest = repo.findTopByEmailAndUsedFalseOrderByCreatedAtDesc(emailAddr);
            if (latest.isPresent()
                    && latest.get().getCreatedAt().plusSeconds(resendCooldownSeconds).isAfter(Instant.now())) {
                return false;
            }
            generateAndSendLocked(emailAddr);
            return true;
        }
    }

    /** Must be called while holding the lock for this address. Marks the previous unused code as used. */
    protected void generateAndSendLocked(String emailAddr) {
        Instant now = Instant.now();
        Optional<EmailOtp> latest = repo.findTopByEmailAndUsedFalseOrderByCreatedAtDesc(emailAddr);
        if (latest.isPresent()) {
            Instant nextAllowed = latest.get().getCreatedAt().plusSeconds(resendCooldownSeconds);
            if (nextAllowed.isAfter(now)) {
                long remaining = Math.max(1, Duration.between(now, nextAllowed).getSeconds() + 1);
                throw new IllegalArgumentException("Please wait " + remaining + " seconds before requesting another code.");
            }
        }
        if (repo.countByEmailAndCreatedAtAfter(emailAddr, now.minus(Duration.ofMinutes(15))) >= 5) {
            throw new IllegalStateException("Too many OTP requests. Please try again later.");
        }

        String code = randomDigits(length);
        latest.ifPresent(x -> { x.setUsed(true); repo.save(x); });
        repo.save(EmailOtp.builder()
                .email(emailAddr)
                .code(encoder.encode(code))
                .expiresAt(now.plus(expiryMinutes, ChronoUnit.MINUTES))
                .used(false)
                .attempts(0)
                .build());
        email.sendOtpEmail(emailAddr, code, expiryMinutes);
    }

    /** Checks the code against the latest unused one. A correct code is consumed; a wrong one counts as an attempt. */
    @Transactional
    public boolean verify(String rawEmail, String submitted) {
        String emailAddr = rawEmail.trim().toLowerCase(Locale.ROOT);
        EmailOtp otp = repo.findTopByEmailAndUsedFalseOrderByCreatedAtDesc(emailAddr).orElse(null);
        if (otp == null || otp.isExpired() || otp.getAttempts() >= 5) return false;
        if (!encoder.matches(submitted, otp.getCode())) {
            otp.setAttempts(otp.getAttempts() + 1);
            repo.save(otp);
            return false;
        }
        otp.setUsed(true);
        repo.save(otp);
        return true;
    }

    private String randomDigits(int n) {
        StringBuilder b = new StringBuilder(n);
        for (int i = 0; i < n; i++) b.append(RANDOM.nextInt(10));
        return b.toString();
    }
}
