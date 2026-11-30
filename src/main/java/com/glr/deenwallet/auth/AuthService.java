package com.glr.deenwallet.auth;

import com.glr.deenwallet.config.JwtService;
import com.glr.deenwallet.email.EmailService;
import com.glr.deenwallet.otp.OtpService;
import com.glr.deenwallet.user.AccountNumberGenerator;
import com.glr.deenwallet.user.User;
import com.glr.deenwallet.user.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Customer sign-up, login, refresh tokens, password reset and PIN handling. Admin accounts are handled elsewhere:
 * every lookup here is limited to the USER role. Used by AuthController and other services that verify a PIN.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AuthService {

    private static final int USER_PIN_MAX_ATTEMPTS = 3;

    // User password login protection: account-based, not IP-only.
    private static final int USER_LOGIN_MAX_FAILURES = 5;
    private static final Duration USER_LOGIN_WINDOW = Duration.ofMinutes(15);
    private static final Duration USER_LOGIN_LOCK_DURATION = Duration.ofMinutes(5);

    // Password-reset tokens are short-lived, single-use and stored only as a hash. The raw token goes
    // only into the reset link emailed to the customer.
    private static final Duration PASSWORD_RESET_TOKEN_LIFETIME = Duration.ofMinutes(30);
    private static final SecureRandom PASSWORD_RESET_RANDOM = new SecureRandom();

    // Forgot-PIN recovery uses its own code and token, separate from password reset.
    private static final SecureRandom PIN_RESET_OTP_RANDOM = new SecureRandom();
    private static final int PIN_RESET_OTP_LENGTH = 6;
    private static final int PIN_RESET_OTP_MAX_ATTEMPTS = 5;
    private static final Duration PIN_RESET_OTP_LIFETIME = Duration.ofMinutes(10);
    private static final Duration PIN_RESET_TOKEN_LIFETIME = Duration.ofMinutes(10);
    /** One lock object per email, so parallel PIN recovery requests for the same address run one at a time. */
    private final ConcurrentHashMap<String, Object> pinResetLocks = new ConcurrentHashMap<>();
    private final UnknownLoginGuard unknownLogins = new UnknownLoginGuard();
    /** Last time a "sign-in paused" email was sent per account, in epoch millis. Kept in memory only. */
    private final ConcurrentHashMap<UUID, Long> pauseMailAt = new ConcurrentHashMap<>();
    /** Hash used only to spend password-check time for unknown emails. Created on first use. */
    private volatile String dummyHash;

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final AccountNumberGenerator accountNumberGenerator;
    private final EmailService emailService;
    private final OtpService otpService;
    private final RefreshTokenRepository refreshTokenRepository;
    private final PasswordResetTokenRepository passwordResetTokenRepository;
    private final PinResetChallengeRepository pinResetChallengeRepository;
    private final BiometricCredentialRepository biometricCredentialRepository;
    private final DeviceSessionService deviceSessions;

    @Transactional
    public void register(RegisterRequest request) {
        String email = normalizeEmail(request.getEmail());
        String username = request.getUsername().trim();
        String phone = request.getPhone().trim();

        Optional<User> existingByEmail = userRepository.findByEmailAndRole(email, "USER");
        if (existingByEmail.isPresent()) {
            User existing = existingByEmail.get();
            if (existing.isEmailVerified()) {
                throw new IllegalArgumentException("Email already registered");
            }
            if (isSameUnconfirmedRegistration(existing, request, username, phone)) {
                // The customer is repeating a registration whose answer never reached them (for example the
                // connection dropped after the server had saved it). The account is already waiting for its
                // email code, so do not fail with "already registered". Make sure a code is on its way and
                // answer like a first registration, so the app opens the confirmation window.
                otpService.sendUnlessRecent(email);
                log.info("Repeated registration resumed for unconfirmed account: {}", email);
                return;
            }
            // Same email with different details, still unconfirmed: never overwrite the waiting account,
            // because that would let a stranger replace someone's pending password. Point to the confirmation step.
            throw new IllegalArgumentException(PENDING_CONFIRMATION_MESSAGE);
        }

        // Customer usernames are separate from admin usernames (like email and phone).
        if (userRepository.findByUsernameAndRole(username, "USER").isPresent()) {
            throw new IllegalArgumentException("Username already taken");
        }

        if (userRepository.findByPhoneAndRole(phone, "USER").isPresent()) {
            throw new IllegalArgumentException("Phone number already registered");
        }

        User user = User.builder()
                .fullName(request.getFullName().trim())
                .username(username)
                .phone(phone)
                .email(email)
                .passwordHash(passwordEncoder.encode(request.getPassword()))
                .pinHash(passwordEncoder.encode(request.getPin()))
                .accountNumber(accountNumberGenerator.generate())
                .active(true)
                .locked(false)
                .pinAttempts(0)
                .emailVerified(false)
                .phoneVerified(false)
                .role("USER")
                .loginFailedAttempts(0)
                .adminRecoveryRequired(false)
                .build();

        userRepository.save(user);
        otpService.generateAndSend(email);
        log.info("User registered successfully: {}", email);
    }

    /** The frontend recognises the start of this text and opens the email confirmation window. */
    public static final String PENDING_CONFIRMATION_MESSAGE =
            "This email is registered but not confirmed yet. Enter the confirmation code we emailed you, or request a new code.";

    /** Exactly the same submission as the waiting, unconfirmed account (name, username, phone, password and PIN). */
    private boolean isSameUnconfirmedRegistration(User existing, RegisterRequest request, String username, String phone) {
        return !existing.isEmailVerified()
                && username.equals(existing.getUsername())
                && phone.equals(existing.getPhone())
                && request.getFullName().trim().equals(existing.getFullName())
                && existing.getPasswordHash() != null
                && passwordEncoder.matches(request.getPassword(), existing.getPasswordHash())
                && existing.getPinHash() != null
                && passwordEncoder.matches(request.getPin(), existing.getPinHash());
    }

    @Transactional
    public void confirmEmail(String email, String code) {
        String normalizedEmail = normalizeEmail(email);

        User user = userRepository.findByEmailAndRole(normalizedEmail, "USER")
                .orElseThrow(() -> new IllegalArgumentException("User not found"));

        if (user.isEmailVerified()) {
            return;
        }

        if (!otpService.verify(normalizedEmail, code.trim())) {
            throw new IllegalArgumentException("Invalid or expired verification code");
        }

        user.setEmailVerified(true);
        userRepository.save(user);
        log.info("Email verified for {}", normalizedEmail);

        // The welcome email is separate from the confirmation code email.
        emailService.sendWelcomeEmail(user);
    }

    /** Sends a new confirmation code to an account whose email is not confirmed yet. */
    @Transactional
    public void resendOtp(String email) {
        String normalizedEmail = normalizeEmail(email);

        User user = userRepository.findByEmailAndRole(normalizedEmail, "USER")
                .orElseThrow(() -> new IllegalArgumentException("User not found"));

        if (user.isEmailVerified()) {
            throw new IllegalArgumentException("Email is already verified");
        }

        otpService.generateAndSend(normalizedEmail);
    }

    /**
     * Customer login. Admin accounts cannot sign in here.
     *
     * Password failures are counted per account. Five failures inside the 15-minute window pause
     * password login for five minutes. A successful login clears the count.
     */
    public AuthController.LoginResponse login(LoginRequest request) {
        String email = normalizeEmail(request.getEmail());

        // A customer and an admin account may share an email address, so the lookup must name the USER role.
        User user = userRepository.findByEmailAndRole(email, "USER").orElse(null);
        if (user == null) {
            throw unknownAccountFailure(email, request.getPassword());
        }

        checkUserLoginRateLimit(user);

        if (!passwordEncoder.matches(request.getPassword(), user.getPasswordHash())) {
            com.glr.deenwallet.monitoring.SecurityTag.tag("LOGIN_FAILED", email);
            registerFailedUserLogin(user);

            User state = userRepository.findById(user.getId()).orElse(user);

            if (state.getLoginLockedUntil() != null
                    && state.getLoginLockedUntil().isAfter(Instant.now())) {

                if (state.getLoginFailedAttempts() == USER_LOGIN_MAX_FAILURES) {
                    notifyPasswordPause(state); // this very try started the pause: tell the owner
                }
                throw new UserLoginRateLimitedException(
                        "Too many incorrect login attempts. Login is temporarily paused until "
                                + state.getLoginLockedUntil()
                                + ". Please try again later or contact support.",
                        state.getLoginLockedUntil()
                );
            }

            throw new InvalidUserLoginException(buildLoginFailureMessage(state));
        }

        // The password is correct. Check account status and email confirmation before issuing tokens.
        ensureUsable(user);

        if (!user.isEmailVerified()) {
            throw new EmailVerificationRequiredException(
                    "Please verify your email before logging in."
            );
        }

        clearUserLoginFailures(user);

        com.glr.deenwallet.monitoring.SecurityTag.good();
        return issueLoginResponse(user);
    }

    /**
     * Creates a short-lived password-reset token for the user and returns the raw token.
     *
     * Only the SHA-256 hash is stored. Earlier unused reset tokens for the same user are invalidated first.
     * The caller puts the raw token into the reset link sent to the customer.
     */
    @Transactional
    public String createPasswordResetToken(User user) {
        if (user == null || user.getId() == null) {
            throw new IllegalArgumentException("User is required");
        }

        Instant now = Instant.now();

        // Only one reset token may be valid per account at a time.
        passwordResetTokenRepository.markAllUsedForUser(user.getId(), now);

        byte[] randomBytes = new byte[32];
        PASSWORD_RESET_RANDOM.nextBytes(randomBytes);

        String rawToken = Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(randomBytes);

        String tokenHash = hashPasswordResetToken(rawToken);

        PasswordResetToken resetToken = PasswordResetToken.builder()
                .userId(user.getId())
                .tokenHash(tokenHash)
                .expiresAt(now.plus(PASSWORD_RESET_TOKEN_LIFETIME))
                .usedAt(null)
                .build();

        passwordResetTokenRepository.save(resetToken);

        return rawToken;
    }

    /**
     * Starts a password reset for a customer account: creates the token and emails the reset link.
     *
     * The returned raw token is for internal use only and is never stored. An email that is not
     * registered is rejected with an error (see the product decision below).
     */
    @Transactional
    public Optional<String> requestPasswordReset(String email) {
        String normalizedEmail = normalizeEmail(email);

        if (normalizedEmail.isBlank()) {
            throw new IllegalArgumentException("Enter your registered email address.");
        }

        // Product decision: an unregistered email is rejected, so a mistyped address is caught at once
        // instead of the customer waiting for an email that never comes.
        User user = userRepository.findByEmailAndRole(normalizedEmail, "USER")
                .orElseThrow(() -> new IllegalArgumentException(
                        "No account is registered with this email address."));

        String rawToken = createPasswordResetToken(user);

        emailService.sendPasswordResetEmail(user, rawToken);

        log.info("Password reset requested for USER account: {}", normalizedEmail);

        return Optional.of(rawToken);
    }

    /**
     * Sets a new password using a raw password-reset token.
     *
     * The token must exist, be unused and not be expired. It is marked as used so it works only once.
     */
    @Transactional
    public void resetPassword(String rawToken, String newPassword) {
        if (rawToken == null || rawToken.isBlank()) {
            throw new IllegalArgumentException("Invalid or expired password reset token");
        }

        if (newPassword == null || newPassword.isBlank()) {
            throw new IllegalArgumentException("Password is required");
        }
        if (newPassword.length() < 8 || newPassword.length() > 128) {
            throw new IllegalArgumentException("Password must be between 8 and 128 characters");
        }

        String tokenHash = hashPasswordResetToken(rawToken.trim());

        PasswordResetToken resetToken =
                passwordResetTokenRepository.findByTokenHash(tokenHash)
                        .orElseThrow(() ->
                                new IllegalArgumentException(
                                        "Invalid or expired password reset token"));

        if (resetToken.isUsed() || resetToken.isExpired()) {
            throw new IllegalArgumentException("Invalid or expired password reset token");
        }

        User user = userRepository.findById(resetToken.getUserId())
                .orElseThrow(() ->
                        new IllegalArgumentException(
                                "Invalid or expired password reset token"));

        if (!"USER".equals(user.getRole())) {
            throw new IllegalArgumentException(
                    "Invalid or expired password reset token");
        }

        user.setPasswordHash(passwordEncoder.encode(newPassword));
        userRepository.save(user);

        // Revoke all refresh tokens so old sessions cannot get new access tokens.
        refreshTokenRepository.revokeAllForUser(user.getId());

        // A password reset also cancels biometric login on every phone.
        biometricCredentialRepository.revokeAllForUser(user.getId());

        resetToken.setUsedAt(Instant.now());
        passwordResetTokenRepository.save(resetToken);
    }

    /**
     * Starts Forgot-PIN recovery by emailing a 6-digit code. It does not use PasswordResetToken and
     * does not issue a login token.
     *
     * An unknown, inactive or unconfirmed email returns quietly, so the response never shows whether an
     * account exists. Limits: one request per 60 seconds and five per 15 minutes for each email.
     */
    @Transactional
    public void requestPinReset(String email) {
        String normalizedEmail = normalizeEmail(email);
        if (normalizedEmail.isBlank()) {
            return;
        }

        Object lock = pinResetLocks.computeIfAbsent(normalizedEmail, key -> new Object());
        try {
            synchronized (lock) {
                Instant now = Instant.now();

                Optional<PinResetChallenge> latest =
                        pinResetChallengeRepository.findTopByEmailOrderByCreatedAtDesc(normalizedEmail);

                if (latest.isPresent()) {
                    Instant nextAllowed = latest.get().getCreatedAt().plusSeconds(60);
                    if (nextAllowed.isAfter(now)) {
                        throw new IllegalArgumentException(
                                "Please wait before requesting another PIN recovery code."
                        );
                    }
                }

                if (pinResetChallengeRepository.countByEmailAndCreatedAtAfter(
                        normalizedEmail,
                        now.minus(Duration.ofMinutes(15))
                ) >= 5) {
                    throw new IllegalStateException(
                            "Too many PIN recovery requests. Please try again later."
                    );
                }

                Optional<User> userOptional =
                        userRepository.findByEmailAndRole(normalizedEmail, "USER");

                // Return quietly so the response does not reveal whether the email has an account.
                if (userOptional.isEmpty()) {
                    return;
                }

                User user = userOptional.get();

                if (!user.isActive() || !user.isEmailVerified()) {
                    return;
                }

                pinResetChallengeRepository.invalidateActiveChallenges(
                        normalizedEmail,
                        now
                );

                String otp = randomPinResetOtp();
                PinResetChallenge challenge = PinResetChallenge.create(
                        user.getId(),
                        normalizedEmail,
                        passwordEncoder.encode(otp),
                        now.plus(PIN_RESET_OTP_LIFETIME)
                );

                pinResetChallengeRepository.save(challenge);

                emailService.sendOtpEmail(
                        normalizedEmail,
                        otp,
                        (int) PIN_RESET_OTP_LIFETIME.toMinutes()
                );

                log.info("PIN recovery code requested.");
            }
        } finally {
            pinResetLocks.remove(normalizedEmail, lock);
        }
    }

    /**
     * Checks the Forgot-PIN email code and returns a one-time recovery token valid for 10 minutes.
     * No access or refresh token is issued. Five wrong codes make the request unusable.
     */
    @Transactional
    public String verifyPinResetCode(String email, String code) {
        String normalizedEmail = normalizeEmail(email);

        if (normalizedEmail.isBlank()
                || code == null
                || !code.trim().matches("\\d{6}")) {
            throw new IllegalArgumentException("Invalid or expired verification code");
        }

        Object lock = pinResetLocks.computeIfAbsent(normalizedEmail, key -> new Object());
        try {
            synchronized (lock) {
                PinResetChallenge challenge =
                        pinResetChallengeRepository
                                .findTopByEmailAndOtpUsedFalseOrderByCreatedAtDesc(normalizedEmail)
                                .orElseThrow(() ->
                                        new IllegalArgumentException(
                                                "Invalid or expired verification code"
                                        ));

                Instant now = Instant.now();

                if (challenge.isOtpExpired()
                        || challenge.getOtpAttempts() >= PIN_RESET_OTP_MAX_ATTEMPTS) {
                    throw new IllegalArgumentException("Invalid or expired verification code");
                }

                if (!passwordEncoder.matches(code.trim(), challenge.getOtpHash())) {
                    challenge.setOtpAttempts(challenge.getOtpAttempts() + 1);
                    pinResetChallengeRepository.save(challenge);
                    throw new IllegalArgumentException("Invalid or expired verification code");
                }

                challenge.setOtpUsed(true);

                String rawRecoveryToken = generatePinRecoveryToken();
                challenge.setResetTokenHash(hashPinResetToken(rawRecoveryToken));
                challenge.setResetTokenExpiresAt(now.plus(PIN_RESET_TOKEN_LIFETIME));
                challenge.setResetTokenUsedAt(null);

                pinResetChallengeRepository.save(challenge);

                return rawRecoveryToken;
            }
        } finally {
            pinResetLocks.remove(normalizedEmail, lock);
        }
    }

    /** Sets a new 4-digit PIN using the recovery token from verifyPinResetCode. It does not log the customer in. */
    @Transactional
    public void resetPin(String rawRecoveryToken, String newPin) {
        if (rawRecoveryToken == null || rawRecoveryToken.isBlank()) {
            throw new IllegalArgumentException("Invalid or expired PIN recovery authorization");
        }

        if (newPin == null || !newPin.matches("\\d{4}")) {
            throw new IllegalArgumentException("PIN must be exactly 4 digits");
        }

        String tokenHash = hashPinResetToken(rawRecoveryToken.trim());

        PinResetChallenge challenge =
                pinResetChallengeRepository
                        .findByResetTokenHashAndResetTokenUsedAtIsNull(tokenHash)
                        .orElseThrow(() ->
                                new IllegalArgumentException(
                                        "Invalid or expired PIN recovery authorization"
                                ));

        if (challenge.isResetTokenExpired()) {
            throw new IllegalArgumentException(
                    "Invalid or expired PIN recovery authorization"
            );
        }

        User user = userRepository.findById(challenge.getUserId())
                .orElseThrow(() ->
                        new IllegalArgumentException(
                                "Invalid or expired PIN recovery authorization"
                        ));

        if (!"USER".equals(user.getRole())) {
            throw new IllegalArgumentException(
                    "Invalid or expired PIN recovery authorization"
            );
        }

        ensureUsable(user);

        user.setPinHash(passwordEncoder.encode(newPin));
        user.setPinAttempts(0);
        userRepository.save(user);

        challenge.setResetTokenUsedAt(Instant.now());
        pinResetChallengeRepository.save(challenge);

        log.info("PIN recovery completed.");
    }

    private String randomPinResetOtp() {
        StringBuilder code = new StringBuilder(PIN_RESET_OTP_LENGTH);
        for (int i = 0; i < PIN_RESET_OTP_LENGTH; i++) {
            code.append(PIN_RESET_OTP_RANDOM.nextInt(10));
        }
        return code.toString();
    }

    private String generatePinRecoveryToken() {
        byte[] randomBytes = new byte[32];
        PIN_RESET_OTP_RANDOM.nextBytes(randomBytes);

        return Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(randomBytes);
    }

    private String hashPinResetToken(String rawToken) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(
                    rawToken.getBytes(StandardCharsets.UTF_8)
            );

            return Base64.getUrlEncoder()
                    .withoutPadding()
                    .encodeToString(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(
                    "Unable to create PIN recovery authorization",
                    e
            );
        }
    }

    private String hashPasswordResetToken(String rawToken) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(
                    rawToken.getBytes(StandardCharsets.UTF_8)
            );

            return Base64.getUrlEncoder()
                    .withoutPadding()
                    .encodeToString(hash);
        } catch (NoSuchAlgorithmException e) {
            // Every Java runtime must provide SHA-256, so this should not happen.
            throw new IllegalStateException(
                    "Unable to create password reset token",
                    e
            );
        }
    }

    /** How long an already-used refresh token may be presented again (lost-response protection). */
    private static final Duration REFRESH_REUSE_GRACE = Duration.ofMinutes(5);

    /** Swaps a valid refresh token for a new access and refresh token pair, keeping the same device session. */
    @Transactional
    public AuthController.LoginResponse refreshToken(String rawRefreshToken) {
        if (!jwtService.isValid(rawRefreshToken)
                || !jwtService.isRefreshToken(rawRefreshToken)) {

            throw new IllegalArgumentException("Invalid or expired refresh token");
        }

        String jti = jwtService.extractJti(rawRefreshToken);

        RefreshToken stored = refreshTokenRepository.findByJti(jti)
                .orElseThrow(() ->
                        new IllegalArgumentException("Invalid or revoked refresh token"));

        if (stored.getExpiresAt().isBefore(Instant.now())) {
            throw new IllegalArgumentException("Invalid or expired refresh token");
        }

        // Refresh tokens are single use. If the response never reached the phone (network drop, app closed
        // mid-refresh), the phone still holds the old token. Accept it again for a short time after it was
        // rotated, so the customer is not logged out by a lost response. Tokens revoked by logout or password
        // reset have no revokedAt, so they get no grace.
        boolean reusedInGrace = false;
        if (stored.isRevoked()) {
            Instant rotatedAt = stored.getRevokedAt();
            reusedInGrace = rotatedAt != null
                    && rotatedAt.plus(REFRESH_REUSE_GRACE).isAfter(Instant.now());
            if (!reusedInGrace) {
                throw new IllegalArgumentException("Invalid or expired refresh token");
            }
        }

        UUID userId = UUID.fromString(
                jwtService.extractUserId(rawRefreshToken)
        );

        if (!stored.getUserId().equals(userId)) {
            throw new IllegalArgumentException("Invalid refresh token");
        }

        User user = userRepository.findById(userId)
                .orElseThrow(() -> new IllegalArgumentException("User not found"));

        if (isAdmin(user)) {
            throw new IllegalArgumentException("Invalid user refresh token");
        }

        ensureUsable(user);

        if (!reusedInGrace) {
            stored.setRevoked(true);
            stored.setRevokedAt(Instant.now());
            refreshTokenRepository.save(stored);
        }

        return issueLoginResponse(user, stored);
    }

    @Transactional
    public void logout(String rawRefreshToken) {
        if (rawRefreshToken == null || rawRefreshToken.isBlank()) {
            return;
        }

        try {
            String jti = jwtService.extractJti(rawRefreshToken);

            refreshTokenRepository.findByJti(jti).ifPresent(token -> {
                token.setRevoked(true);
                refreshTokenRepository.save(token);
            });

        } catch (Exception ignored) {
            // Logout is idempotent: an invalid or unknown token is ignored.
        }
    }

    @Transactional
    public void setPin(UUID userId, String pin, String currentPassword) {
        if (pin == null || !pin.matches("\\d{4}")) {
            throw new IllegalArgumentException("PIN must be exactly 4 digits");
        }

        User user = userRepository.findById(userId)
                .orElseThrow(() -> new IllegalArgumentException("User not found"));

        ensureUsable(user);

        // The PIN protects money movement, so changing it re-checks the account password. A stolen access
        // token alone must not be enough to take over the PIN.
        if (currentPassword == null
                || currentPassword.isBlank()
                || !passwordEncoder.matches(
                currentPassword,
                user.getPasswordHash())) {

            throw new IllegalArgumentException("Current password is incorrect");
        }

        user.setPinHash(passwordEncoder.encode(pin));
        user.setPinAttempts(0);
        userRepository.save(user);
    }

    /**
     * Checks a customer's 4-digit PIN before a sensitive action. PIN failures are counted separately from
     * password failures. Three wrong PINs lock the account until an admin unlocks it.
     */
    public void verifyPin(UUID userId, String pin) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new IllegalArgumentException("User not found"));

        ensureUsable(user);

        if (pin == null || !pin.matches("\\d{4}")) {
            throw new IllegalArgumentException("PIN must be exactly 4 digits");
        }

        if (user.getPinHash() == null || user.getPinHash().isBlank()) {
            throw new PinNotSetException(
                    "PIN has not been set. Please set your PIN in Profile."
            );
        }

        if (passwordEncoder.matches(pin, user.getPinHash())) {
            if (user.getPinAttempts() > 0) {          // nothing to clear when the PIN is right the first time
                userRepository.clearFailedPinAttempts(userId);
            }
            return;
        }

        Instant now = Instant.now();

        com.glr.deenwallet.monitoring.SecurityTag.tag("PIN_FAILED");
        int changed = userRepository.recordFailedPinAttempt(
                userId,
                now
        );

        User lockedState = userRepository.findById(userId).orElse(user);

        int attempts = lockedState.getPinAttempts();

        if (attempts >= USER_PIN_MAX_ATTEMPTS
                || lockedState.isLocked()) {

            // Only the request that actually locked the account sends the email (changed == 1), so repeated
            // or parallel PIN submissions do not send duplicate lock emails.
            if (changed == 1 && lockedState.isLocked()) {
                log.info("Account {} locked after {} wrong PIN attempts - queueing lock email",
                        lockedState.getAccountNumber(), attempts);
                try {
                    emailService.sendAccountLockedEmail(lockedState, "pin");
                } catch (Exception e) {
                    log.error(
                            "Unable to queue user lock email for {}",
                            lockedState.getEmail(),
                            e
                    );
                }
            } else {
                log.info("Account {} already locked (changed={}, attempts={}) - no new lock email",
                        lockedState.getAccountNumber(), changed, attempts);
            }

            throw new AccountPinLockedException(
                    "Account blocked because the PIN was entered incorrectly 3 times. Please contact support to reactivate your account."
            );
        }

        throw new IncorrectPinException(
                "Incorrect PIN. "
                        + (USER_PIN_MAX_ATTEMPTS - attempts)
                        + " attempt(s) remaining."
        );
    }

    private void checkUserLoginRateLimit(User user) {
        Instant now = Instant.now();

        Instant lastFailure = user.getLastLoginFailedAt();
        Instant lockedUntil = user.getLoginLockedUntil();

        if (lockedUntil != null && lockedUntil.isAfter(now)) {
            throw new UserLoginRateLimitedException(
                    "Too many incorrect login attempts. Login is temporarily paused until "
                            + lockedUntil
                            + ". Please try again later or contact support.",
                    lockedUntil
            );
        }

        // The temporary pause has ended: start a fresh failure window.
        if (lockedUntil != null && !lockedUntil.isAfter(now)) {
            clearUserLoginFailures(user);
            return;
        }

        // Also reset old failures once the 15-minute window has passed.
        if (lastFailure != null
                && lastFailure.plus(USER_LOGIN_WINDOW).isBefore(now)) {

            clearUserLoginFailures(user);
        }
    }

    private void registerFailedUserLogin(User user) {
        Instant now = Instant.now();
        Instant lockedUntil = now.plus(USER_LOGIN_LOCK_DURATION);

        userRepository.recordUserPasswordFailure(
                user.getId(),
                now,
                lockedUntil
        );
    }

    /** Tells the account owner that sign-in was paused (at most one email per hour per account, so nobody can mail-bomb them). */
    private void notifyPasswordPause(User state) {
        try {
            long now = System.currentTimeMillis();
            if (pauseMailAt.size() > 5000) pauseMailAt.clear();
            Long before = pauseMailAt.get(state.getId());
            if (before != null && now - before < 3_600_000L) return;
            pauseMailAt.put(state.getId(), now);
            emailService.sendAccountLockedEmail(state, "password");
        } catch (RuntimeException e) {
            log.warn("Could not queue the sign-in pause email: {}", e.toString());
        }
    }

    private String buildLoginFailureMessage(User user) {
        User state = userRepository.findById(user.getId()).orElse(user);

        if (state.getLoginLockedUntil() != null
                && state.getLoginLockedUntil().isAfter(Instant.now())) {

            return "Too many incorrect login attempts. Login is temporarily paused until "
                    + state.getLoginLockedUntil()
                    + ". Please try again later or contact support.";
        }

        // The wording is the same for every email so a bot cannot learn which emails have an account.
        return "Invalid email or password." + attemptsLeftNote(state.getLoginFailedAttempts());
    }

    /** " You have N attempt(s) left before login is paused for 5 minutes." - the same words for every email. */
    private static String attemptsLeftNote(int failures) {
        int left = USER_LOGIN_MAX_FAILURES - failures;
        if (left <= 0 || left >= USER_LOGIN_MAX_FAILURES) return "";
        return " You have " + left + (left == 1 ? " attempt" : " attempts")
                + " left before login is paused for 5 minutes.";
    }

    /**
     * An email that is not registered gets exactly what a registered one gets with a wrong password: the same
     * words, the same time (a password check is still run) and the same pause after 5 tries.
     */
    private RuntimeException unknownAccountFailure(String email, String password) {
        com.glr.deenwallet.monitoring.SecurityTag.tag("LOGIN_UNKNOWN", email);
        burnPasswordTime(password);
        // A clear answer for someone who mistyped or has no account yet. There is no account to lock, so
        // nothing is paused and no countdown is shown. The per-device request limit still applies.
        return new InvalidUserLoginException("No account was found with this email. Check the email or tap Sign up to create an account.");
    }

    /** Spends the same time a real password check would, so the reply time does not give an unknown email away. */
    private void burnPasswordTime(String password) {
        try {
            String h = dummyHash;
            if (h == null) {
                h = passwordEncoder.encode("dw-unused-" + UUID.randomUUID());
                dummyHash = h;
            }
            passwordEncoder.matches(password == null ? "" : password, h);
        } catch (RuntimeException ignored) {
            // Only used to match timing, so a failure here is not important.
        }
    }

    private void clearUserLoginFailures(User user) {
        if (user.getLoginFailedAttempts() != 0
                || user.getLoginLockedUntil() != null
                || user.getLastLoginFailedAt() != null) {

            userRepository.clearLoginFailures(user.getId());
        }
    }

    /** Issues tokens for a new login (a new device session). */
    AuthController.LoginResponse issueLoginResponse(User user) {
        return issueLoginResponse(user, null);
    }

    /**
     * Issues a new access + refresh token pair. A token refresh passes the token it replaces, so the
     * session (the "trusted device" the customer sees) stays the same. A real login starts a new one.
     */
    AuthController.LoginResponse issueLoginResponse(User user, RefreshToken previous) {
        String role = user.getRole() == null
                ? "USER"
                : user.getRole();

        UUID sessionId = previous != null && previous.getSessionId() != null
                ? previous.getSessionId()
                : UUID.randomUUID();

        String access = jwtService.generateAccessToken(
                user.getId().toString(),
                role,
                sessionId.toString()
        );

        String refresh = jwtService.generateRefreshToken(
                user.getId().toString(),
                role
        );

        // Details the customer will recognise in "Trusted Devices".
        String userAgent = null;
        String ip = null;
        String requestDeviceKey = null;
        try {
            if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes) {
                userAgent = attributes.getRequest().getHeader("User-Agent");
                ip = attributes.getRequest().getRemoteAddr();
                requestDeviceKey = DeviceInfo.cleanDeviceKey(attributes.getRequest().getHeader("X-Device-Id"));
            }
        } catch (RuntimeException ignored) {
            // Device details are optional. They must never block a login.
        }

        Instant now = Instant.now();
        DeviceInfo.Parsed parsed = DeviceInfo.parse(userAgent);
        String deviceKey = previous != null && previous.getDeviceKey() != null ? previous.getDeviceKey() : requestDeviceKey;
        String deviceName = previous != null && previous.getDeviceName() != null ? previous.getDeviceName() : parsed.name();
        String devicePlatform = previous != null && previous.getDevicePlatform() != null ? previous.getDevicePlatform() : parsed.platform();
        Instant firstLogin = previous == null
                ? now
                : (previous.getFirstLoginAt() != null ? previous.getFirstLoginAt() : previous.getCreatedAt());

        if (previous == null && deviceKey != null) {
            // Logging in again on the same device replaces its older session instead of listing it twice.
            deviceSessions.endSessionsOfDevice(user.getId(), deviceKey);
        }

        refreshTokenRepository.save(
                RefreshToken.builder()
                        .jti(jwtService.extractJti(refresh))
                        .userId(user.getId())
                        .expiresAt(
                                jwtService.extractExpiration(refresh)
                                        .toInstant()
                        )
                        .revoked(false)
                        .sessionId(sessionId)
                        .deviceKey(deviceKey)
                        .deviceName(deviceName)
                        .devicePlatform(devicePlatform)
                        .lastIp(ip)
                        .lastUsedAt(now)
                        .firstLoginAt(firstLogin)
                        .build()
        );

        return new AuthController.LoginResponse(
                access,
                refresh,
                user.getFirstName(),
                user.getAccountNumber(),
                role
        );
    }

    private void ensureUsable(User user) {
        if (!user.isActive()) {
            throw new IllegalStateException(
                    "Account is inactive. Please contact support."
            );
        }

        if (user.isLocked()) {
            throw new AccountLockedException(
                    "Account is locked. Please contact support."
            );
        }
    }

    private boolean isAdmin(User user) {
        return "ADMIN".equals(user.getRole())
                || "SUPER_ADMIN".equals(user.getRole());
    }

    private String normalizeEmail(String email) {
        return email == null
                ? ""
                : email.trim().toLowerCase(Locale.ROOT);
    }

    public static class InvalidUserLoginException
            extends IllegalArgumentException {

        public InvalidUserLoginException(String message) {
            super(message);
        }
    }

    public static class EmailVerificationRequiredException
            extends IllegalStateException {

        public EmailVerificationRequiredException(String message) {
            super(message);
        }
    }

    public static class UserLoginRateLimitedException
            extends IllegalStateException {

        private final Instant lockedUntil;

        public UserLoginRateLimitedException(
                String message,
                Instant lockedUntil
        ) {
            super(message);
            this.lockedUntil = lockedUntil;
        }

        public Instant getLockedUntil() {
            return lockedUntil;
        }
    }

    public static class IncorrectPinException
            extends IllegalArgumentException {

        public IncorrectPinException(String message) {
            super(message);
        }
    }

    public static class AccountPinLockedException
            extends IllegalStateException {

        public AccountPinLockedException(String message) {
            super(message);
        }
    }

    public static class AccountLockedException
            extends IllegalStateException {

        public AccountLockedException(String message) {
            super(message);
        }
    }

    public static class PinNotSetException
            extends IllegalStateException {

        public PinNotSetException(String message) {
            super(message);
        }
    }
}