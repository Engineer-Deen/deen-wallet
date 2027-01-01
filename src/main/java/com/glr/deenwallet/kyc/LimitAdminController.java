package com.glr.deenwallet.kyc;

import com.glr.deenwallet.user.User;
import com.glr.deenwallet.user.UserRepository;
import com.glr.deenwallet.wallet.WalletService;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;

/** Admin side of account types and limits. Changing a limit needs the admin's PIN. /api/admin/** is already limited to ADMIN and SUPER_ADMIN; the role is checked again here. */
@RestController
@RequestMapping("/api/admin/limits")
public class LimitAdminController {

    public record ProfileIn(String pin, String profile, BigDecimal dailyLimit, BigDecimal maxBalance, String note) { }

    public record AskIn(String message) { }

    public record DecideIn(String pin, String action, String note, String profile, BigDecimal dailyLimit, BigDecimal maxBalance) { }

    private final LimitProfileService service;
    private final UserRepository users;
    private final WalletService wallet;

    public LimitAdminController(LimitProfileService service, UserRepository users, WalletService wallet) {
        this.service = service;
        this.users = users;
        this.wallet = wallet;
    }

    @GetMapping("/user/{userId}")
    public ResponseEntity<Map<String, Object>> view(@PathVariable("userId") UUID userId) {
        admin();
        return ResponseEntity.ok(service.adminView(userId));
    }

    @PostMapping("/user/{userId}/profile")
    public ResponseEntity<Map<String, Object>> profile(@PathVariable("userId") UUID userId, @RequestBody ProfileIn r) {
        User me = admin();
        wallet.verifyPin(me, r.pin());
        return ResponseEntity.ok(service.saveProfile(me, userId, r.profile(), r.dailyLimit(), r.maxBalance(), r.note()));
    }

    @PostMapping("/user/{userId}/ask")
    public ResponseEntity<Map<String, Object>> ask(@PathVariable("userId") UUID userId, @RequestBody AskIn r) {
        return ResponseEntity.ok(service.askMore(admin(), userId, r.message()));
    }

    @PostMapping("/requests/{id}/decide")
    public ResponseEntity<Map<String, Object>> decide(@PathVariable("id") UUID id, @RequestBody DecideIn r) {
        User me = admin();
        wallet.verifyPin(me, r.pin());
        return ResponseEntity.ok(service.decide(me, id, r.action(), r.note(), r.profile(), r.dailyLimit(), r.maxBalance()));
    }

    @GetMapping("/requests/{id}/files/{fileId}")
    public ResponseEntity<Map<String, String>> file(@PathVariable("id") UUID id, @PathVariable("fileId") UUID fileId) {
        return ResponseEntity.ok()
                .header("Cache-Control", "no-store")
                .body(service.adminFile(admin(), id, fileId));
    }

    private User admin() {
        Authentication a = SecurityContextHolder.getContext().getAuthentication();
        if (a == null || !a.isAuthenticated()) throw new SecurityException("Not authenticated");
        User u = users.findById(UUID.fromString((String) a.getPrincipal()))
                .orElseThrow(() -> new SecurityException("User not found"));
        if (!"ADMIN".equals(u.getRole()) && !"SUPER_ADMIN".equals(u.getRole()))
            throw new SecurityException("Access denied: admin only");
        if (!u.isActive()) throw new SecurityException("Admin account is inactive.");
        return u;
    }
}
