package com.glr.deenwallet.agent;

import com.glr.deenwallet.user.User;
import com.glr.deenwallet.user.UserRepository;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;

/** The Developer account and business wallet of the Agents app (/api/agent/business). Agents only. */
@RestController
@RequestMapping("/api/agent/business")
public class BusinessController {

    public record ApplyIn(String businessName, String businessType, String website, String description, String purpose, String expectedVolume,
                          String signedName, boolean accepted, String agreementVersion) { }

    private final BusinessService service;
    private final UserRepository users;

    public BusinessController(BusinessService service, UserRepository users) {
        this.service = service;
        this.users = users;
    }

    @GetMapping
    public ResponseEntity<Map<String, Object>> status() {
        return ResponseEntity.ok(service.status(me().getId()));
    }

    @PostMapping("/apply")
    public ResponseEntity<Map<String, Object>> apply(@RequestBody ApplyIn r, HttpServletRequest req) {
        return ResponseEntity.ok(service.apply(me().getId(), r.businessName(), r.businessType(), r.website(), r.description(), r.purpose(),
                r.expectedVolume(), r.signedName(), r.accepted(), r.agreementVersion(), req.getRemoteAddr()));
    }

    private User me() {
        Authentication a = SecurityContextHolder.getContext().getAuthentication();
        if (a == null || !a.isAuthenticated()) throw new SecurityException("Not authenticated");
        User u = users.findById(UUID.fromString(String.valueOf(a.getPrincipal()))).orElseThrow(() -> new SecurityException("User not found"));
        if (!"AGENT".equals(u.getRole()) || !u.isActive()) throw new SecurityException("Access denied");
        return u;
    }
}
