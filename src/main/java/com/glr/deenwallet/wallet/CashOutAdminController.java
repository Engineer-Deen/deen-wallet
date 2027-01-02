package com.glr.deenwallet.wallet;

import com.glr.deenwallet.user.User;
import com.glr.deenwallet.user.UserRepository;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;

/** The Cash Out menu of the Admin app: totals, volume, every customer's cash out history, and cancelling a stuck request. Super admins only. */
@RestController
@RequestMapping("/api/admin/cashouts")
public class CashOutAdminController {

    public record CancelIn(String pin) { }

    private final CashOutService service;
    private final UserRepository users;

    public CashOutAdminController(CashOutService service, UserRepository users) {
        this.service = service;
        this.users = users;
    }

    @GetMapping("/summary")
    public ResponseEntity<Map<String, Object>> summary(@RequestParam(name = "period", defaultValue = "MONTH") String period) {
        superAdmin();
        return ResponseEntity.ok(service.adminSummary(period));
    }

    @GetMapping
    public ResponseEntity<Map<String, Object>> list(@RequestParam(name = "status", defaultValue = "ALL") String status,
                                                    @RequestParam(name = "q", defaultValue = "") String q,
                                                    @RequestParam(name = "page", defaultValue = "0") int page) {
        superAdmin();
        return ResponseEntity.ok(service.adminList(status, q, page));
    }

    @PostMapping("/{id}/cancel")
    public ResponseEntity<Map<String, Boolean>> cancel(@PathVariable("id") UUID id, @RequestBody CancelIn r) {
        service.adminCancel(superAdmin(), id, r == null ? null : r.pin());
        return ResponseEntity.ok(Map.of("cancelled", true));
    }

    private User superAdmin() {
        Authentication a = SecurityContextHolder.getContext().getAuthentication();
        if (a == null || !a.isAuthenticated()) throw new SecurityException("Not authenticated");
        User u = users.findById(UUID.fromString((String) a.getPrincipal())).orElseThrow(() -> new SecurityException("User not found"));
        if (!"SUPER_ADMIN".equals(u.getRole())) throw new SecurityException("Access denied: super admin only");
        if (!u.isActive()) throw new SecurityException("Admin account is inactive.");
        return u;
    }
}
