package com.glr.deenwallet.config;

import com.glr.deenwallet.user.AccountNumberGenerator;
import com.glr.deenwallet.user.User;
import com.glr.deenwallet.user.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

import java.util.Locale;

/**
 * Creates the first super admin at startup from the ADMIN_EMAIL, ADMIN_PASSWORD and ADMIN_PHONE settings.
 * An existing admin account is left unchanged unless the force-reset flag is on.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AdminInitializer {
    private final UserRepository repo;
    private final PasswordEncoder encoder;
    private final AccountNumberGenerator accounts;

    @Value("${app.admin.email:}") private String email;
    @Value("${app.admin.password:}") private String password;
    @Value("${app.admin.phone:}") private String phone;

    // Security: off by default. Turn it on only for one deliberate restart, when an operator
    // must recover a locked or disabled super admin outside the normal email-OTP recovery flow.
    // If it stays on, every startup would reset the password and clear the lock, recovery and
    // active state, so anyone who knows ADMIN_PASSWORD could undo an intentional lockout.
    // Restart once with it on, then set it back to false or remove it.
    @Value("${app.admin.force-reset:false}") private boolean forceReset;

    @EventListener(ApplicationReadyEvent.class)
    public void init() {
        if (email == null || email.isBlank() || password == null || password.isBlank()) {
            log.info("Admin bootstrap skipped; set ADMIN_EMAIL and ADMIN_PASSWORD only when bootstrapping a new admin.");
            return;
        }

        String normalizedEmail = email.trim().toLowerCase(Locale.ROOT);

        repo.findByEmailAndRole(normalizedEmail, "SUPER_ADMIN")
                .or(() -> repo.findByEmailAndRole(normalizedEmail, "ADMIN"))
                .ifPresentOrElse(user -> {
                    if (!forceReset) {
                        // The account already exists. Leave it unchanged: a restart must never
                        // alter the password hash or the locked, active and recovery flags.
                        // To recover it on purpose, use the email-OTP recovery flow or restart
                        // once with ADMIN_FORCE_RESET=true.
                        return;
                    }

                    log.warn("ADMIN_FORCE_RESET is enabled - resetting password and clearing lock/recovery state for {}. " +
                            "Turn this flag off after this restart.", normalizedEmail);

                    boolean changed = false;
                    if (!"SUPER_ADMIN".equals(user.getRole())) {
                        user.setRole("SUPER_ADMIN");
                        changed = true;
                    }
                    if (!encoder.matches(password, user.getPasswordHash())) {
                        user.setPasswordHash(encoder.encode(password));
                        changed = true;
                    }
                    if (user.isLocked() || user.getLoginFailedAttempts() > 0 || user.isAdminRecoveryRequired() || user.getPinAttempts() > 0 || !user.isActive()) {
                        user.setLocked(false);
                        user.setLockedAt(null);
                        user.setLockedBy(null);
                        user.setLoginFailedAttempts(0);
                        user.setLoginLockedUntil(null);
                        user.setLastLoginFailedAt(null);
                        user.setAdminRecoveryRequired(false);
                        user.setPinAttempts(0);
                        user.setActive(true);
                        changed = true;
                    }
                    if (changed) {
                        repo.save(user);
                    }
                }, () -> {
                    // A "superadmin" account exists but its email or role does not match
                    // ADMIN_EMAIL. Skip creation instead of failing startup, because the
                    // username is unique and a second account would be rejected anyway.
                    if (repo.findByUsernameAndRole("superadmin", "SUPER_ADMIN").isPresent()) {
                        log.warn("Admin bootstrap skipped: a 'superadmin' account already exists but does not match " +
                                "ADMIN_EMAIL. No account was created or changed.");
                        return;
                    }

                    if (phone == null || !phone.matches("^\\+232\\d{8}$")) {
                        throw new IllegalStateException("ADMIN_PHONE is required in +232XXXXXXXX format when creating the initial super admin.");
                    }

                    User admin = User.builder()
                            .email(normalizedEmail)
                            .passwordHash(encoder.encode(password))
                            .fullName("DeenWallet Administrator")
                            .username("superadmin")
                            .accountNumber(accounts.generate())
                            .active(true)
                            .emailVerified(true)
                            .locked(false)
                            .phone(phone)
                            .pinHash("")
                            .phoneVerified(false)
                            .role("SUPER_ADMIN")
                            .mainAdmin(true)
                            .build();

                    try {
                        repo.save(admin);
                        log.info("Super admin created for configured email");
                    } catch (DataIntegrityViolationException e) {
                        // Duplicate email, phone or username: log it and keep the application running.
                        log.error("Admin bootstrap failed (email, phone or username already in use). " +
                                "The application will continue without creating the admin. " +
                                "Check ADMIN_EMAIL / ADMIN_PHONE against existing accounts.");
                    }
                });
    }
}