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
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Send abroad in the Agents app (/api/agent/abroad). Agents only. */
@RestController
@RequestMapping("/api/agent/abroad")
public class AgentAbroadController {

    public record QuoteIn(Long corridorId, BigDecimal amount) { }

    private final AgentAbroadService service;
    private final UserRepository users;

    public AgentAbroadController(AgentAbroadService service, UserRepository users) {
        this.service = service;
        this.users = users;
    }

    @GetMapping("/config")
    public ResponseEntity<Map<String, Object>> config() {
        return ResponseEntity.ok(service.config(me().getId()));
    }

    @PostMapping("/quote")
    public ResponseEntity<Map<String, Object>> quote(@RequestBody QuoteIn r) {
        return ResponseEntity.ok(service.quote(me().getId(), r.corridorId(), r.amount()));
    }

    @PostMapping("/send")
    public ResponseEntity<Map<String, Object>> send(@RequestBody AgentAbroadService.SendIn r) {
        return ResponseEntity.ok(service.send(me().getId(), r));
    }

    @GetMapping("/transfers")
    public ResponseEntity<List<Map<String, Object>>> recent() {
        return ResponseEntity.ok(service.recent(me().getId(), 10));
    }

    @GetMapping("/transfers/{id}")
    public ResponseEntity<Map<String, Object>> one(@PathVariable UUID id) {
        return ResponseEntity.ok(service.get(me().getId(), id));
    }

    private User me() {
        Authentication a = SecurityContextHolder.getContext().getAuthentication();
        if (a == null || !a.isAuthenticated()) throw new SecurityException("Not authenticated");
        User u = users.findById(UUID.fromString(String.valueOf(a.getPrincipal()))).orElseThrow(() -> new SecurityException("User not found"));
        if (!"AGENT".equals(u.getRole()) || !u.isActive()) throw new SecurityException("Access denied");
        return u;
    }
}
