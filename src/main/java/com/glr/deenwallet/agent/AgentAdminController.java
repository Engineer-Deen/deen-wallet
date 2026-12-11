package com.glr.deenwallet.agent;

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

/** The Agents menu of the Admin app (/api/admin/agents). Super admins only. */
@RestController
@RequestMapping("/api/admin/agents")
public class AgentAdminController {

    public record DecisionIn(String action, String reason, String pin) { }

    private final AgentAdminService service;
    private final UserRepository users;

    public AgentAdminController(AgentAdminService service, UserRepository users) {
        this.service = service;
        this.users = users;
    }

    @GetMapping("/summary")
    public ResponseEntity<Map<String, Object>> summary() {
        superAdmin();
        return ResponseEntity.ok(service.summary());
    }

    @GetMapping
    public ResponseEntity<Map<String, Object>> list(@RequestParam(name = "status", defaultValue = "ALL") String status,
                                                    @RequestParam(name = "q", defaultValue = "") String q,
                                                    @RequestParam(name = "page", defaultValue = "0") int page) {
        superAdmin();
        return ResponseEntity.ok(service.list(status, q, page));
    }

    @GetMapping("/{id}")
    public ResponseEntity<Map<String, Object>> detail(@PathVariable("id") UUID id) {
        superAdmin();
        return ResponseEntity.ok(service.detail(id));
    }

    @GetMapping("/{id}/photo/{kind}")
    public ResponseEntity<Map<String, String>> photo(@PathVariable("id") UUID id, @PathVariable("kind") String kind) {
        return ResponseEntity.ok(service.photo(superAdmin(), id, kind));
    }

    @PostMapping("/{id}/decision")
    public ResponseEntity<Map<String, Object>> decide(@PathVariable("id") UUID id, @RequestBody DecisionIn r) {
        return ResponseEntity.ok(service.decide(superAdmin(), id, r.action(), r.reason(), r.pin()));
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
