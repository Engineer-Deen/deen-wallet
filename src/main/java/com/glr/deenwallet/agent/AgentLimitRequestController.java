package com.glr.deenwallet.agent;

import com.glr.deenwallet.kyc.LimitProfileService;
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

/** The request an admin sent to an agent asking for more details to update the business limits. Every call acts on the signed-in agent only. */
@RestController
@RequestMapping("/api/agent/business/limit-request")
public class AgentLimitRequestController {

    public record FileIn(String name, String data) { }

    public record SubmitIn(String profile, String schoolOrEmployer, String idNumber, String reason, BigDecimal monthlyAmount) { }

    private final LimitProfileService service;

    public AgentLimitRequestController(LimitProfileService service) {
        this.service = service;
    }

    @GetMapping
    public ResponseEntity<Map<String, Object>> mine() {
        return ResponseEntity.ok(service.mine(currentUserId()));
    }

    @PostMapping("/files")
    public ResponseEntity<Map<String, Object>> addFile(@RequestBody FileIn r) {
        return ResponseEntity.ok(service.addFile(currentUserId(), r.name(), r.data()));
    }

    @PostMapping("/files/{id}/remove")
    public ResponseEntity<Map<String, Object>> removeFile(@PathVariable("id") UUID id) {
        return ResponseEntity.ok(service.removeFile(currentUserId(), id));
    }

    @PostMapping("/submit")
    public ResponseEntity<Map<String, Object>> submit(@RequestBody SubmitIn r) {
        return ResponseEntity.ok(service.submit(currentUserId(), r.profile(), r.schoolOrEmployer(), r.idNumber(), r.reason(), r.monthlyAmount()));
    }

    private UUID currentUserId() {
        Authentication a = SecurityContextHolder.getContext().getAuthentication();
        if (a == null || !a.isAuthenticated()) throw new SecurityException("Not authenticated");
        return UUID.fromString((String) a.getPrincipal());
    }
}
