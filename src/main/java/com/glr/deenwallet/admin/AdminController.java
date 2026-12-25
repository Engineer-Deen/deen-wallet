package com.glr.deenwallet.admin;

import com.glr.deenwallet.monitoring.ErrorLog;
import com.glr.deenwallet.monitoring.ErrorLogRepository;
import com.glr.deenwallet.monitoring.ErrorReportRequest;
import com.glr.deenwallet.notification.NotificationResponse;
import com.glr.deenwallet.notification.NotificationService;
import com.glr.deenwallet.notification.PushNotificationService;
import com.glr.deenwallet.transaction.Transaction;
import com.glr.deenwallet.transaction.TransactionRepository;
import com.glr.deenwallet.user.User;
import com.glr.deenwallet.user.UserRepository;
import com.glr.deenwallet.email.EmailService;
import com.glr.deenwallet.otp.OtpService;
import lombok.Data;
import jakarta.validation.Valid; import jakarta.validation.constraints.Email; import jakarta.validation.constraints.NotBlank; import jakarta.validation.constraints.NotEmpty; import jakarta.validation.constraints.Pattern; import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * REST endpoints used by the Admin app under /api/admin: customer and admin account management,
 * transaction lookup, error logs, support contact and dashboard stats.
 * Every call requires an active admin or super admin. Rules for who may manage whom are in
 * {@link #canManage}.
 */
@Slf4j
@RestController
@RequestMapping("/api/admin")
@RequiredArgsConstructor
public class AdminController {

    private final UserRepository userRepository;
    private final TransactionRepository transactionRepository;
    private final com.glr.deenwallet.transaction.TransactionArchiveRepository transactionArchiveRepository;
    private final ErrorLogRepository errorLogRepository;
    private final AdminService adminService;
    private final PasswordEncoder passwordEncoder;
    private final com.glr.deenwallet.user.AccountNumberGenerator accountNumberGenerator;
    private final EmailService emailService;
    private final OtpService otpService;
    private final NotificationService notificationService;
    private final PushNotificationService pushNotificationService;
    private final com.glr.deenwallet.user.AccountDeletionService accountDeletion;
    private final com.glr.deenwallet.settings.SupportContactService supportContact;

    @GetMapping("/me")
    public ResponseEntity<AdminUserResponse> me() {
        User user = getCurrentUser();
        validateAdmin();
        return ResponseEntity.ok(AdminUserResponse.from(user));
    }

    @PutMapping("/profile/verify-email")
    public ResponseEntity<AdminUserResponse> verifyOwnAdminEmail() {
        User user = getCurrentUser();
        validateAdmin();
        user.setEmailVerified(true);
        userRepository.save(user);
        return ResponseEntity.ok(AdminUserResponse.from(user));
    }

    /** A super admin edits their own details (name, username, email, phone). Needs the account password. */
    @PutMapping("/profile")
    public ResponseEntity<AdminUserResponse> updateOwnProfile(@Valid @RequestBody UpdateOwnProfileRequest request) {
        User me = getCurrentUser();
        validateSuperAdmin(me);
        if (request.getCurrentPassword() == null || request.getCurrentPassword().isBlank()
                || !passwordEncoder.matches(request.getCurrentPassword(), me.getPasswordHash())) {
            throw new IllegalArgumentException("Current password is incorrect.");
        }
        String email = request.getEmail().trim().toLowerCase(java.util.Locale.ROOT);
        String phone = request.getPhone().trim();
        String username = request.getUsername().trim();
        boolean emailTaken = userRepository.findByEmailAndRole(email, "ADMIN").filter(x -> !x.getId().equals(me.getId())).isPresent()
                || userRepository.findByEmailAndRole(email, "SUPER_ADMIN").filter(x -> !x.getId().equals(me.getId())).isPresent();
        if (emailTaken) throw new IllegalArgumentException("Email already registered");
        boolean phoneTaken = userRepository.findByPhoneAndRole(phone, "ADMIN").filter(x -> !x.getId().equals(me.getId())).isPresent()
                || userRepository.findByPhoneAndRole(phone, "SUPER_ADMIN").filter(x -> !x.getId().equals(me.getId())).isPresent();
        if (phoneTaken) throw new IllegalArgumentException("Phone number already registered");
        if (userRepository.findAdminByUsername(username).filter(x -> !x.getId().equals(me.getId())).isPresent()) {
            throw new IllegalArgumentException("Username already in use");
        }
        boolean emailChanged = !email.equalsIgnoreCase(me.getEmail());
        boolean phoneChanged = !phone.equals(me.getPhone());
        me.setFullName(request.getFullName().trim());
        me.setUsername(username);
        me.setEmail(email);
        me.setPhone(phone);
        if (emailChanged) me.setEmailVerified(false);
        if (phoneChanged) me.setPhoneVerified(false);
        userRepository.save(me);
        if (emailChanged) {
            try {
                otpService.generateAndSend(me.getEmail());
            } catch (Exception e) {
                log.warn("Super admin {} changed their email but the verification email could not be sent: {}", me.getId(), e.toString());
            }
        }
        log.info("Super admin {} edited their own details", me.getId());
        return ResponseEntity.ok(AdminUserResponse.from(me));
    }

    /** Sends an in-app notification (and a push) to the chosen customers. Admin accounts cannot be targeted. */
    @PostMapping("/notifications")
    public ResponseEntity<List<NotificationResponse>> sendInAppNotification(
            @Valid @RequestBody AdminNotificationRequest request) {
        validateAdmin();

        List<UUID> userIds = request.getUserIds().stream().distinct().toList();
        if (userIds.isEmpty()) {
            throw new IllegalArgumentException("At least one user is required.");
        }

        List<User> users = userRepository.findAllById(userIds);
        if (users.size() != userIds.size()) {
            throw new IllegalArgumentException("One or more users could not be found.");
        }

        for (User user : users) {
            if (!"USER".equals(user.getRole())) {
                throw new IllegalArgumentException("In-app notifications can only be sent to customer users.");
            }
        }

        List<NotificationResponse> notifications = userIds.stream()
                .map(userId -> {
                    NotificationResponse notification = notificationService.create(
                            userId,
                            "ADMIN_MESSAGE",
                            request.getTitle().trim(),
                            request.getMessage().trim(),
                            null,
                            null
                    );

                    pushNotificationService.sendToUser(
                            userId,
                            notification.title(),
                            notification.message(),
                            Map.of(
                                    "type", "ADMIN_MESSAGE",
                                    "notificationId", notification.id().toString()
                            )
                    );

                    return notification;
                })
                .toList();

        log.info("Admin {} sent an in-app notification to {} user(s)",
                getCurrentUser().getEmail(), notifications.size());

        return ResponseEntity.ok(notifications);
    }

    // Lists customers, newest first. The role filter and ordering run in SQL (idx_users_role_created_at).
    // Optional ?limit= (default 5000, max 10000) and ?page= (0-based) for larger user bases, and ?q= to search.
    // The Users screen asks for 60 at a time.
    @GetMapping("/users")
    public ResponseEntity<List<AdminUserResponse>> listUsers(
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) Integer page,
            @RequestParam(required = false) String q) {
        validateAdmin();
        int size = limit == null ? 5000 : Math.max(1, Math.min(limit, 10000));
        int pageIndex = page == null ? 0 : Math.max(0, page);
        PageRequest paging = PageRequest.of(pageIndex, size, Sort.by(Sort.Direction.DESC, "createdAt"));
        List<User> users;
        if (q != null && !q.isBlank()) {
            // The Users screen searches here, so it only ever downloads the matching customers.
            String text = q.trim().toLowerCase(java.util.Locale.ROOT);
            if (text.length() > 60) text = text.substring(0, 60);
            users = userRepository.searchCustomers(text, paging);
        } else {
            users = userRepository.findByRole("USER", paging);
        }
        return ResponseEntity.ok(users.stream().map(AdminUserResponse::from).toList());
    }

    @GetMapping("/users/{id}")
    public ResponseEntity<AdminUserResponse> getUser(@PathVariable UUID id) {
        validateAdmin();
        User user = userRepository.findById(id).orElseThrow(() -> new IllegalArgumentException("User not found"));
        return ResponseEntity.ok(AdminUserResponse.from(user));
    }

    @PutMapping("/users/{id}/toggle")
    public ResponseEntity<AdminUserResponse> toggleUser(@PathVariable UUID id, @RequestBody ToggleUserRequest request) {
        User currentUser = getCurrentUser();
        validateAdmin();
        User targetUser = userRepository.findById(id).orElseThrow(() -> new IllegalArgumentException("User not found"));
        requireManage(currentUser, targetUser);
        User updated = adminService.toggleUserActive(id, request.isActive());
        return ResponseEntity.ok(AdminUserResponse.from(updated));
    }

    @PutMapping("/users/{userId}/lock")
    public ResponseEntity<Void> lockUser(@PathVariable UUID userId) {
        User currentUser = getCurrentUser();
        validateAdmin();
        User targetUser = userRepository.findById(userId).orElseThrow(() -> new IllegalArgumentException("User not found"));
        requireManage(currentUser, targetUser);
        adminService.lockUser(userId);
        return ResponseEntity.noContent().build();
    }

    @PutMapping("/users/{userId}/unlock")
    public ResponseEntity<AdminUserResponse> unlockUser(@PathVariable UUID userId) {
        validateAdmin();
        User targetUser = userRepository.findById(userId).orElseThrow(() -> new IllegalArgumentException("User not found"));
        requireManage(getCurrentUser(), targetUser);
        User unlocked = adminService.unlockUser(userId);
        return ResponseEntity.ok(AdminUserResponse.from(unlocked));
    }

    @PutMapping("/users/{userId}/reset-login-protection")
    public ResponseEntity<AdminUserResponse> resetLoginProtection(@PathVariable UUID userId) {
        User current = getCurrentUser();
        validateAdmin();
        User target = userRepository.findById(userId)
                .orElseThrow(() -> new IllegalArgumentException("User not found"));

        requireManage(current, target);

        User updated = adminService.resetLoginProtection(userId);
        return ResponseEntity.ok(AdminUserResponse.from(updated));
    }

    @GetMapping("/admins")
    public ResponseEntity<List<AdminUserResponse>> listAdmins() {
        User currentUser = getCurrentUser();
        validateSuperAdmin(currentUser);
        // Reads only admin rows, so customer accounts are never loaded.
        PageRequest firstPage = PageRequest.of(0, 200, Sort.by(Sort.Direction.DESC, "createdAt"));
        List<User> admins = new java.util.ArrayList<>(userRepository.findByRole("SUPER_ADMIN", firstPage));
        admins.addAll(userRepository.findByRole("ADMIN", firstPage));
        return ResponseEntity.ok(admins.stream().map(AdminUserResponse::from).toList());
    }

    @PostMapping("/admins")
    public ResponseEntity<AdminUserResponse> createAdmin(@Valid @RequestBody CreateAdminRequest request) {
        User currentUser = getCurrentUser();
        validateSuperAdmin(currentUser);
        return ResponseEntity.ok(AdminUserResponse.from(createAccount(request, "ADMIN", currentUser)));
    }

    /** Only the main super admin can create another super admin. */
    @PostMapping("/super-admins")
    public ResponseEntity<AdminUserResponse> createSuperAdmin(@Valid @RequestBody CreateAdminRequest request) {
        User currentUser = getCurrentUser();
        validateMainAdmin(currentUser);
        return ResponseEntity.ok(AdminUserResponse.from(createAccount(request, "SUPER_ADMIN", currentUser)));
    }

    private User createAccount(CreateAdminRequest request, String role, User creator) {
        String email = request.getEmail().trim().toLowerCase(java.util.Locale.ROOT);

        boolean adminEmailExists =
                userRepository.findByEmailAndRole(email, "ADMIN").isPresent()
                        || userRepository.findByEmailAndRole(email, "SUPER_ADMIN").isPresent();

        if (adminEmailExists) {
            throw new IllegalArgumentException("Email already registered");
        }

        String username = request.getUsername().trim();
        if (userRepository.findAdminByUsername(username).isPresent()) {
            throw new IllegalArgumentException("Username already in use");
        }

        String phone = request.getPhone().trim();

        boolean adminPhoneExists =
                userRepository.findByPhoneAndRole(phone, "ADMIN").isPresent()
                        || userRepository.findByPhoneAndRole(phone, "SUPER_ADMIN").isPresent();

        if (adminPhoneExists) {
            throw new IllegalArgumentException("Phone number already registered");
        }
        if (request.getPin() == null || !request.getPin().matches("^\\d{4}$")) {
            throw new IllegalArgumentException("PIN must be exactly 4 digits.");
        }

        User newAdmin = User.builder()
                .email(email)
                .passwordHash(passwordEncoder.encode(request.getPassword()))
                .fullName(request.getFullName())
                .username(username)
                .deniedSections("ADMIN".equals(role) ? "send-abroad,agents,transactions" : "")
                .accountNumber(accountNumberGenerator.generate())
                .active(true)
                .emailVerified(false)
                .locked(false)
                .phone(phone)
                .pinHash(passwordEncoder.encode(request.getPin()))
                .phoneVerified(false)
                .role(role)
                .mainAdmin(false)
                .createdBy(creator.getId())
                .build();
        userRepository.save(newAdmin);
        return newAdmin;
    }

    /** Edit an admin's (or, for the main super admin, a super admin's) details. */
    @PutMapping("/admins/{id}")
    public ResponseEntity<AdminUserResponse> editAdmin(@PathVariable UUID id, @Valid @RequestBody EditAdminRequest request) {
        User current = getCurrentUser();
        validateSuperAdmin(current);
        User target = userRepository.findById(id).orElseThrow(() -> new IllegalArgumentException("Admin not found"));
        if (!"ADMIN".equals(target.getRole()) && !"SUPER_ADMIN".equals(target.getRole())) {
            throw new IllegalArgumentException("That account is not an admin.");
        }
        requireManage(current, target);

        String email = request.getEmail().trim().toLowerCase(java.util.Locale.ROOT);
        String phone = request.getPhone().trim();
        String username = request.getUsername().trim();
        boolean emailTaken = userRepository.findByEmailAndRole(email, "ADMIN").filter(x -> !x.getId().equals(target.getId())).isPresent()
                || userRepository.findByEmailAndRole(email, "SUPER_ADMIN").filter(x -> !x.getId().equals(target.getId())).isPresent();
        if (emailTaken) throw new IllegalArgumentException("Email already registered");
        boolean phoneTaken = userRepository.findByPhoneAndRole(phone, "ADMIN").filter(x -> !x.getId().equals(target.getId())).isPresent()
                || userRepository.findByPhoneAndRole(phone, "SUPER_ADMIN").filter(x -> !x.getId().equals(target.getId())).isPresent();
        if (phoneTaken) throw new IllegalArgumentException("Phone number already registered");
        if (userRepository.findAdminByUsername(username).filter(x -> !x.getId().equals(target.getId())).isPresent()) {
            throw new IllegalArgumentException("Username already in use");
        }
        String newPin = request.getNewPin() == null ? "" : request.getNewPin().trim();
        if (!newPin.isEmpty() && !newPin.matches("^\\d{4}$")) throw new IllegalArgumentException("PIN must be exactly 4 digits.");
        String newPassword = request.getNewPassword() == null ? "" : request.getNewPassword();
        if (!newPassword.isEmpty() && newPassword.length() < 8) throw new IllegalArgumentException("Password must be at least 8 characters.");

        boolean emailChanged = !email.equalsIgnoreCase(target.getEmail());
        boolean phoneChanged = !phone.equals(target.getPhone());
        target.setFullName(request.getFullName().trim());
        target.setUsername(username);
        target.setEmail(email);
        target.setPhone(phone);
        if (emailChanged) target.setEmailVerified(false);
        if (phoneChanged) target.setPhoneVerified(false);
        if (!newPin.isEmpty()) {
            target.setPinHash(passwordEncoder.encode(newPin));
            target.setPinAttempts(0);
        }
        if (!newPassword.isEmpty()) target.setPasswordHash(passwordEncoder.encode(newPassword));
        userRepository.save(target);
        if (emailChanged) {
            try {
                otpService.generateAndSend(target.getEmail());
            } catch (Exception e) {
                log.warn("Admin email changed for {} but the verification email could not be sent: {}", target.getId(), e.toString());
            }
        }
        log.info("Admin {} edited the details of admin {}", current.getEmail(), target.getId());
        return ResponseEntity.ok(AdminUserResponse.from(target));
    }

    /** Any admin can delete a customer account. */
    @DeleteMapping("/users/{id}")
    public ResponseEntity<Void> deleteCustomer(@PathVariable UUID id, jakarta.servlet.http.HttpServletRequest http) {
        User current = getCurrentUser();
        validateAdmin();
        User target = userRepository.findById(id).orElseThrow(() -> new IllegalArgumentException("User not found"));
        if (!"USER".equals(target.getRole())) {
            throw new AdminAccessException("Only customer accounts can be deleted here.");
        }
        http.setAttribute("auditTargetName", target.getFullName());
        accountDeletion.delete(id);
        log.info("Admin {} deleted customer account {}", current.getEmail(), id);
        return ResponseEntity.noContent().build();
    }

    /** Only a super admin can delete an admin (the main super admin also the super admins it created), never their own account. */
    @DeleteMapping("/admins/{id}")
    public ResponseEntity<Void> deleteAdmin(@PathVariable UUID id, jakarta.servlet.http.HttpServletRequest http) {
        User current = getCurrentUser();
        validateSuperAdmin(current);
        User target = userRepository.findById(id).orElseThrow(() -> new IllegalArgumentException("Admin not found"));
        if (current.getId().equals(target.getId())) {
            throw new AdminAccessException("You cannot delete your own account.");
        }
        if (!"ADMIN".equals(target.getRole()) && !"SUPER_ADMIN".equals(target.getRole())) {
            throw new IllegalArgumentException("That account is not an admin.");
        }
        requireManage(current, target);
        http.setAttribute("auditTargetName", target.getFullName());
        accountDeletion.delete(id);
        log.info("Admin {} deleted admin account {}", current.getEmail(), id);
        return ResponseEntity.noContent().build();
    }

    /** Switch sections on or off for one admin (super admins are never limited). */
    @PutMapping("/admins/{id}/access")
    public ResponseEntity<AdminUserResponse> setAdminAccess(@PathVariable UUID id, @RequestBody AccessRequest request) {
        User current = getCurrentUser();
        validateSuperAdmin(current);
        User target = userRepository.findById(id).orElseThrow(() -> new IllegalArgumentException("Admin not found"));
        if (!"ADMIN".equals(target.getRole())) {
            throw new IllegalArgumentException("Access can only be limited for admins. Super admins can open everything.");
        }
        requireManage(current, target);
        List<String> denied = AdminSections.parse(request.getDenied() == null ? "" : String.join(",", request.getDenied()));
        target.setDeniedSections(AdminSections.join(denied));
        userRepository.save(target);
        return ResponseEntity.ok(AdminUserResponse.from(target));
    }

    @PutMapping("/users/{userId}/contact")
    public ResponseEntity<AdminUserResponse> updateUserContact(@PathVariable UUID userId, @Valid @RequestBody UpdateUserContactRequest request) {
        User admin = getCurrentUser();
        validateAdmin();
        User target = userRepository.findById(userId)
                .orElseThrow(() -> new IllegalArgumentException("User not found"));
        if (("ADMIN".equals(target.getRole()) || "SUPER_ADMIN".equals(target.getRole())) && !canManage(admin, target) && !isOwnSuperAdminAccount(admin, target)) {
            throw new AdminAccessException("Only a super admin can change an admin's details, and only the main super admin can change a super admin's.");
        }
        String email = request.getEmail().trim().toLowerCase(java.util.Locale.ROOT);
        String phone = request.getPhone().trim();

        if ("USER".equals(target.getRole())) {
            userRepository.findByEmailAndRole(email, "USER").ifPresent(existing -> {
                if (!existing.getId().equals(target.getId())) {
                    throw new IllegalArgumentException("Email already registered");
                }
            });
        } else if ("ADMIN".equals(target.getRole()) || "SUPER_ADMIN".equals(target.getRole())) {
            boolean adminEmailExists =
                    userRepository.findByEmailAndRole(email, "ADMIN")
                            .filter(existing -> !existing.getId().equals(target.getId()))
                            .isPresent()
                            || userRepository.findByEmailAndRole(email, "SUPER_ADMIN")
                            .filter(existing -> !existing.getId().equals(target.getId()))
                            .isPresent();

            if (adminEmailExists) {
                throw new IllegalArgumentException("Email already registered");
            }
        }
        if ("USER".equals(target.getRole())) {
            userRepository.findByPhoneAndRole(phone, "USER").ifPresent(existing -> {
                if (!existing.getId().equals(target.getId())) {
                    throw new IllegalArgumentException("Phone number already registered");
                }
            });
        } else if ("ADMIN".equals(target.getRole()) || "SUPER_ADMIN".equals(target.getRole())) {
            boolean adminPhoneExists =
                    userRepository.findByPhoneAndRole(phone, "ADMIN")
                            .filter(existing -> !existing.getId().equals(target.getId()))
                            .isPresent()
                            || userRepository.findByPhoneAndRole(phone, "SUPER_ADMIN")
                            .filter(existing -> !existing.getId().equals(target.getId()))
                            .isPresent();

            if (adminPhoneExists) {
                throw new IllegalArgumentException("Phone number already registered");
            }
        }

        String newName = request.getFullName() == null ? "" : request.getFullName().trim().replaceAll("\\s+", " ");
        if (!newName.isEmpty() && "USER".equals(target.getRole())) newName = com.glr.deenwallet.user.PersonName.require(newName);
        boolean nameChanged = !newName.isEmpty() && !newName.equals(target.getFullName());
        if (nameChanged) target.setFullName(newName);
        boolean emailChanged = !email.equalsIgnoreCase(target.getEmail());
        boolean phoneChanged = !phone.equals(target.getPhone());
        target.setEmail(email);
        target.setPhone(phone);
        if (emailChanged) target.setEmailVerified(false);
        if (phoneChanged) target.setPhoneVerified(false);
        userRepository.save(target);
        if (emailChanged) {
            try {
                otpService.generateAndSend(target.getEmail());
                log.info("Verification OTP sent after admin email change for user {}", target.getId());
            } catch (Exception e) {
                log.error("Email changed but verification OTP could not be sent for user {}", target.getId(), e);
                throw new IllegalStateException("Email was changed, but the verification email could not be sent. Please use Resend Verification from the login screen.");
            }
        }
        log.info("Admin {} updated details for user {} (nameChanged={}, emailChanged={}, phoneChanged={})", admin.getEmail(), target.getId(), nameChanged, emailChanged, phoneChanged);
        return ResponseEntity.ok(AdminUserResponse.from(target));
    }

    @PutMapping("/users/{userId}/verify-email")
    public ResponseEntity<AdminUserResponse> verifyUserEmail(@PathVariable UUID userId) {
        User currentUser = getCurrentUser();
        validateAdmin();
        User target = userRepository.findById(userId)
                .orElseThrow(() -> new IllegalArgumentException("User not found"));
        if (("ADMIN".equals(target.getRole()) || "SUPER_ADMIN".equals(target.getRole())) && !canManage(currentUser, target) && !isOwnSuperAdminAccount(currentUser, target)) {
            throw new AdminAccessException("Only a super admin can verify an admin's email, and only the main super admin a super admin's.");
        }
        if (!target.isEmailVerified()) {
            target.setEmailVerified(true);
            userRepository.save(target);
            log.info("Admin {} manually verified email for {}", currentUser.getEmail(), target.getEmail());
            // Customers get the same welcome email as when they verify by OTP (AuthService.confirmEmail).
            // Admin accounts do not, because they are not new customers.
            if ("USER".equals(target.getRole())) {
                emailService.sendWelcomeEmail(target);
            }
        }
        return ResponseEntity.ok(AdminUserResponse.from(target));
    }

    /** Sets the signed-in admin's 4-digit PIN. Needs the current account password. */
    @PostMapping("/pin")
    public ResponseEntity<Void> setAdminPin(@RequestBody SetPinRequest request) {
        User currentUser = getCurrentUser();
        validateAdmin();
        if (request.getNewPin() == null || !request.getNewPin().matches("^\\d{4}$")) {
            throw new IllegalArgumentException("PIN must be exactly 4 digits.");
        }
        if (request.getCurrentPassword() == null || request.getCurrentPassword().isBlank()
                || !passwordEncoder.matches(request.getCurrentPassword(), currentUser.getPasswordHash())) {
            throw new IllegalArgumentException("Current password is incorrect.");
        }
        String hashedPin = passwordEncoder.encode(request.getNewPin());
        currentUser.setPinHash(hashedPin);
        currentUser.setPinAttempts(0);
        userRepository.save(currentUser);
        log.info("PIN updated for admin: {}", currentUser.getEmail());
        return ResponseEntity.noContent().build();
    }

    /**
     * Checks the admin's PIN. Result is given in the status code and the X-Reason header:
     * 403 PIN_NOT_SET, 403 WRONG_PIN, or 429 PIN_DISABLED once two or more attempts have failed.
     */
    @PostMapping("/verify-pin")
    public ResponseEntity<Void> verifyAdminPin(@RequestBody VerifyPinRequest request) {
        User currentUser = getCurrentUser();
        validateAdmin();
        currentUser = userRepository.findById(currentUser.getId()).orElseThrow(() -> new IllegalArgumentException("Admin user not found"));
        String enteredPin = request.getPin();
        if (enteredPin == null || !enteredPin.matches("^\\d{4}$")) {
            throw new IllegalArgumentException("PIN must be exactly 4 digits.");
        }
        if (currentUser.getPinHash() == null || currentUser.getPinHash().isEmpty()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).header("X-Reason", "PIN_NOT_SET").build();
        }

        if (passwordEncoder.matches(enteredPin, currentUser.getPinHash())) {
            userRepository.clearFailedPinAttempts(currentUser.getId());
            return ResponseEntity.ok().build();
        }

        com.glr.deenwallet.monitoring.SecurityTag.tag("PIN_FAILED");
        userRepository.recordFailedPinAttempt(currentUser.getId(), Instant.now());
        User state = userRepository.findById(currentUser.getId()).orElse(currentUser);
        int attempts = state.getPinAttempts();
        if (attempts >= 2) {
            return ResponseEntity.status(429).header("X-Reason", "PIN_DISABLED").build();
        }
        return ResponseEntity.status(HttpStatus.FORBIDDEN).header("X-Reason", "WRONG_PIN").build();
    }

    // Returns the newest 1000 transactions by default, so the call stays fast on a large table.
    // ?limit= (max 5000) and ?page= (0-based) go further back. Older records are still reachable
    // through /transactions/lookup/{identifier} and, once archived, /transactions/archive/{code}
    // (see TransactionArchiveJob).
    @GetMapping("/transactions")
    public ResponseEntity<List<AdminTransactionResponse>> listTransactions(
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) Integer page) {
        validateAdmin();
        int size = limit == null ? 1000 : Math.max(1, Math.min(limit, 5000));
        int pageIndex = page == null ? 0 : Math.max(0, page);
        List<Transaction> transactions = transactionRepository.findAllBy(
                PageRequest.of(pageIndex, size, Sort.by(Sort.Direction.DESC, "createdAt")));
        return ResponseEntity.ok(transactions.stream().map(AdminTransactionResponse::from).toList());
    }

    // Finds a transaction that TransactionArchiveJob moved out of the main list.
    // Archiving never deletes records, so a correct code is always found.
    @GetMapping("/transactions/archive/{code}")
    public ResponseEntity<AdminTransactionResponse> findArchivedTransaction(@PathVariable String code) {
        validateAdmin();
        com.glr.deenwallet.transaction.TransactionArchive archived = transactionArchiveRepository
                .findByTransactionCode(code.toUpperCase())
                .orElseThrow(() -> new IllegalArgumentException("No transaction found with that code, archived or not"));
        User user = userRepository.findById(archived.getUserId()).orElse(null);
        return ResponseEntity.ok(AdminTransactionResponse.from(archived, user));
    }

    @GetMapping("/transactions/{id}")
    public ResponseEntity<AdminTransactionResponse> getTransaction(@PathVariable UUID id) {
        validateAdmin();
        Transaction transaction = transactionRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Transaction not found"));
        return ResponseEntity.ok(AdminTransactionResponse.from(transaction));
    }

    @GetMapping("/transactions/lookup/{identifier}")
    public ResponseEntity<AdminTransactionResponse> lookupTransaction(@PathVariable String identifier) {
        validateAdmin();
        String value = identifier == null ? "" : identifier.trim();
        if (value.isBlank()) throw new IllegalArgumentException("Transaction ID or code is required");

        Transaction transaction = null;
        try {
            transaction = transactionRepository.findById(UUID.fromString(value)).orElse(null);
        } catch (IllegalArgumentException ignored) { }

        if (transaction == null) {
            transaction = transactionRepository.findByTransactionCodeIgnoreCase(value).orElse(null);
        }
        if (transaction == null) throw new IllegalArgumentException("Transaction not found. Use the transaction ID or transaction code shown in the transaction record.");
        User owner = userRepository.findById(transaction.getUserId()).orElse(null);
        return ResponseEntity.ok(AdminTransactionResponse.from(transaction, owner));
    }

    // With ?since=<ISO instant> only errors newer than that time are returned, so the admin Errors tab
    // can poll every few seconds without downloading everything again. Without it, the latest errors are returned.
    @GetMapping("/errors")
    public ResponseEntity<List<AdminErrorLogResponse>> listErrors(
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) Instant since) {
        validateAdmin();
        int maxLimit = limit != null && limit > 0 ? Math.min(limit, 200) : 100;
        List<ErrorLog> errorLogs = since != null
                ? errorLogRepository.findSince(since, PageRequest.of(0, maxLimit))
                : errorLogRepository.findRecent(PageRequest.of(0, maxLimit));
        return ResponseEntity.ok(errorLogs.stream().map(AdminErrorLogResponse::from).toList());
    }

    @GetMapping("/errors/stats")
    public ResponseEntity<AdminErrorStatsResponse> getErrorStats() {
        validateAdmin();
        Instant twentyFourHoursAgo = Instant.now().minus(24, ChronoUnit.HOURS);
        Instant sevenDaysAgo = Instant.now().minus(7, ChronoUnit.DAYS);
        long totalErrors = errorLogRepository.count();
        long errorsLast24h = errorLogRepository.countByCreatedAtAfter(twentyFourHoursAgo);
        long errorsLast7d = errorLogRepository.countByCreatedAtAfter(sevenDaysAgo);
        long userAppErrorsLast24h = errorLogRepository.countBySourceAppAndCreatedAtAfter("user", twentyFourHoursAgo);
        long adminAppErrorsLast24h = errorLogRepository.countBySourceAppAndCreatedAtAfter("admin", twentyFourHoursAgo);
        List<Object[]> typeCounts = errorLogRepository.countGroupByErrorType();
        return ResponseEntity.ok(new AdminErrorStatsResponse(
                totalErrors,
                errorsLast24h,
                errorsLast7d,
                userAppErrorsLast24h,
                adminAppErrorsLast24h,
                typeCounts.stream()
                        .map(row -> new AdminErrorStatsResponse.ErrorTypeCount((String) row[0], ((Number) row[1]).longValue()))
                        .toList()
        ));
    }

    @PostMapping("/errors")
    public ResponseEntity<Void> reportError(@RequestBody ErrorReportRequest request) {
        validateAdmin();
        // This is the admin app's own error channel, so sourceApp is always "admin"
        // whatever the request body says.
        ErrorLog errorLog = ErrorLog.builder()
                .userId(getCurrentUser().getId())
                .errorType(request.getErrorType())
                .message(request.getMessage())
                .statusCode(request.getStatusCode())
                .url(request.getUrl())
                .sourceApp("admin")
                .endpointPath(request.getEndpointPath())
                .httpMethod(request.getHttpMethod())
                .userAgent(request.getUserAgent())
                .actionBuffer(request.getActionBuffer() != null ? String.join(" | ", request.getActionBuffer()) : null)
                .build();
        errorLogRepository.save(errorLog);
        return ResponseEntity.noContent().build();
    }

    @Transactional
    @DeleteMapping("/errors")
    public ResponseEntity<Void> clearErrors() {
        validateAdmin();
        errorLogRepository.deleteAllErrors();
        return ResponseEntity.noContent().build();
    }

    @Transactional
    @DeleteMapping("/errors/old")
    public ResponseEntity<Void> clearOldErrors(@RequestParam int days) {
        validateAdmin();
        Instant cutoff = Instant.now().minus(days, ChronoUnit.DAYS);
        errorLogRepository.deleteByCreatedAtBefore(cutoff);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/support/whatsapp")
    public ResponseEntity<SupportWhatsAppResponse> getSupportWhatsApp() {
        validateAdmin();
        return ResponseEntity.ok(new SupportWhatsAppResponse(supportContact.getWhatsapp()));
    }

    @PutMapping("/support/whatsapp")
    public ResponseEntity<Void> updateSupportWhatsApp(@RequestBody SupportWhatsAppRequest request) {
        validateAdmin();
        String saved = supportContact.setWhatsapp(request.getWhatsappNumber());
        log.info("WhatsApp number updated to: {}", saved);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/stats")
    public ResponseEntity<AdminStatsResponse> getStats() {
        validateAdmin();
        return ResponseEntity.ok(adminService.getStats());
    }

    @Data
    public static class AdminNotificationRequest {
        @NotEmpty(message = "At least one user is required")
        private List<UUID> userIds;

        @NotBlank(message = "Title is required")
        @Size(max = 200, message = "Title must be at most 200 characters")
        private String title;

        @NotBlank(message = "Message is required")
        @Size(max = 2000, message = "Message must be at most 2000 characters")
        private String message;
    }

    @Data
    public static class SupportWhatsAppResponse {
        private String whatsappNumber;
        public SupportWhatsAppResponse() {}
        public SupportWhatsAppResponse(String whatsappNumber) { this.whatsappNumber = whatsappNumber; }
    }

    @Data
    public static class SupportWhatsAppRequest {
        private String whatsappNumber;
        public SupportWhatsAppRequest() {}
        public SupportWhatsAppRequest(String whatsappNumber) { this.whatsappNumber = whatsappNumber; }
    }

    @Data
    public static class CreateAdminRequest {
        @NotBlank @Email private String email;
        @NotBlank private String password;
        @NotBlank
        @jakarta.validation.constraints.Size(max = 100, message = "Full name must be at most 100 characters")
        @Pattern(regexp = "^[^<>]*$", message = "Full name cannot contain '<' or '>'")
        private String fullName;
        @NotBlank
        @jakarta.validation.constraints.Size(max = 40, message = "Username must be at most 40 characters")
        @Pattern(regexp = "^[^<>]*$", message = "Username cannot contain '<' or '>'")
        private String username;
        @NotBlank @Pattern(regexp = "^\\+232\\d{8}$", message = "Phone must be in format +232XXXXXXXX") private String phone;
        private String pin;
    }

    @Data
    public static class EditAdminRequest {
        @NotBlank
        @jakarta.validation.constraints.Size(max = 100, message = "Full name must be at most 100 characters")
        @Pattern(regexp = "^[^<>]*$", message = "Full name cannot contain '<' or '>'")
        private String fullName;
        @NotBlank
        @jakarta.validation.constraints.Size(max = 40, message = "Username must be at most 40 characters")
        @Pattern(regexp = "^[^<>]*$", message = "Username cannot contain '<' or '>'")
        private String username;
        @NotBlank @Email private String email;
        @NotBlank @Pattern(regexp = "^\\+232\\d{8}$", message = "Phone must be in format +232XXXXXXXX") private String phone;
        private String newPin;
        private String newPassword;
    }

    @Data
    public static class UpdateOwnProfileRequest {
        @NotBlank
        @jakarta.validation.constraints.Size(max = 100, message = "Full name must be at most 100 characters")
        @Pattern(regexp = "^[^<>]*$", message = "Full name cannot contain '<' or '>'")
        private String fullName;
        @NotBlank
        @jakarta.validation.constraints.Size(max = 40, message = "Username must be at most 40 characters")
        @Pattern(regexp = "^[^<>]*$", message = "Username cannot contain '<' or '>'")
        private String username;
        @NotBlank @Email private String email;
        @NotBlank @Pattern(regexp = "^\\+232\\d{8}$", message = "Phone must be in format +232XXXXXXXX") private String phone;
        private String currentPassword;
    }

    @Data
    public static class AccessRequest {
        private List<String> denied;
    }

    @Data
    public static class UpdateUserContactRequest {
        @jakarta.validation.constraints.Size(min = 3, max = 100, message = "Full name must be between 3 and 100 characters")
        @Pattern(regexp = "^[^<>]*$", message = "Name cannot contain '<' or '>'")
        private String fullName;
        @NotBlank @Email private String email;
        @NotBlank @Pattern(regexp = "^\\+232\\d{8}$", message = "Phone must be in format +232XXXXXXXX") private String phone;
    }

    @Data
    public static class SetPinRequest {
        private String newPin;
        private String currentPassword;
    }

    @Data
    public static class VerifyPinRequest {
        private String pin;
    }

    /** Loads the signed-in account from the security context; the principal is the user id. */
    private User getCurrentUser() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated()) {
            throw new SecurityException("Not authenticated");
        }
        String userId = (String) auth.getPrincipal();
        return userRepository.findById(UUID.fromString(userId))
                .orElseThrow(() -> new SecurityException("User not found"));
    }

    /** Allows admins and super admins only. The account must be active; a locked admin is blocked, a locked super admin is not. */
    private void validateAdmin() {
        User user = getCurrentUser();
        String role = user.getRole();
        if (!"SUPER_ADMIN".equals(role) && !"ADMIN".equals(role)) {
            throw new SecurityException("Access denied: admin only");
        }
        if (!user.isActive()) throw new SecurityException("Admin account is inactive.");
        if (user.isLocked() && !"SUPER_ADMIN".equals(role)) throw new SecurityException("Admin account is locked. Complete recovery or ask a super admin to unlock it.");
    }

    /**
     * Whether the signed-in admin may control (lock, deactivate, edit, reset) the target account. Never the admin's own account.
     * Any admin can manage customers, a super admin can manage admins, and only the main super admin
     * can manage other super admins (but not itself).
     */
    private boolean canManage(User current, User target) {
        if (current == null || target == null || current.getId().equals(target.getId())) return false;
        if ("USER".equals(target.getRole())) return true;
        if ("ADMIN".equals(target.getRole())) return "SUPER_ADMIN".equals(current.getRole());
        if ("SUPER_ADMIN".equals(target.getRole())) {
            return "SUPER_ADMIN".equals(current.getRole()) && current.isMainAdmin() && !target.isMainAdmin();
        }
        return false;
    }

    /** A super admin may edit their own contact details even though canManage refuses their own account. */
    private boolean isOwnSuperAdminAccount(User current, User target) {
        return current != null && target != null && current.getId().equals(target.getId()) && "SUPER_ADMIN".equals(current.getRole());
    }

    /** Throws AdminAccessException with the reason when canManage is false. */
    private void requireManage(User current, User target) {
        if (canManage(current, target)) return;
        if ("SUPER_ADMIN".equals(target.getRole()) && target.isMainAdmin()) {
            throw new AdminAccessException("The main super admin cannot be changed by anyone else.");
        }
        if ("SUPER_ADMIN".equals(target.getRole())) {
            throw new AdminAccessException("Only the main super admin can manage a super admin.");
        }
        throw new AdminAccessException("Only a super admin can manage an admin account.");
    }

    private void validateMainAdmin(User user) {
        if (!"SUPER_ADMIN".equals(user.getRole()) || !user.isMainAdmin()) {
            throw new AdminAccessException("Only the main super admin can do this.");
        }
    }

    private void validateSuperAdmin(User user) {
        if (!"SUPER_ADMIN".equals(user.getRole())) {
            throw new SecurityException("Access denied: super admin only");
        }
    }
}