package com.glr.deenwallet.agent;

import com.glr.deenwallet.user.User;
import com.glr.deenwallet.user.UserRepository;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;

/** The WAEC pin service of the Agents app (/api/agent/waec). Approved agents only. */
@RestController
@RequestMapping("/api/agent/waec")
public class AgentWaecController {

    public record RequestIn(String occupation, String reason) { }

    public record SellIn(int quantity, String email, String pin, String requestId) { }

    private final AgentWaecService service;
    private final UserRepository users;

    public AgentWaecController(AgentWaecService service, UserRepository users) {
        this.service = service;
        this.users = users;
    }

    @GetMapping("/status")
    public ResponseEntity<Map<String, Object>> status() {
        return ResponseEntity.ok(service.status(me().getId()));
    }

    @PostMapping("/request")
    public ResponseEntity<Map<String, Object>> request(@RequestBody RequestIn r) {
        return ResponseEntity.ok(service.request(me().getId(), r.occupation(), r.reason()));
    }

    @GetMapping("/quote")
    public ResponseEntity<Map<String, Object>> quote(@RequestParam(name = "quantity", defaultValue = "1") int quantity) {
        return ResponseEntity.ok(service.quote(me().getId(), quantity));
    }

    @PostMapping("/sell")
    public ResponseEntity<Map<String, Object>> sell(@RequestBody SellIn r) {
        return ResponseEntity.ok(service.sell(me().getId(), r.quantity(), r.email(), r.pin(), r.requestId()));
    }

    private User me() {
        Authentication a = SecurityContextHolder.getContext().getAuthentication();
        if (a == null || !a.isAuthenticated()) throw new SecurityException("Not authenticated");
        User u = users.findById(UUID.fromString(String.valueOf(a.getPrincipal()))).orElseThrow(() -> new SecurityException("User not found"));
        if (!"AGENT".equals(u.getRole()) || !u.isActive()) throw new SecurityException("Access denied");
        return u;
    }
}
