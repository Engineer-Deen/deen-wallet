package com.glr.deenwallet.agent;

import com.glr.deenwallet.user.User;
import com.glr.deenwallet.user.UserRepository;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;

/** The Agents menu of the Admin app (/api/admin/agents). Super admins, and admins a super admin has given the Agents section. */
@RestController
@RequestMapping("/api/admin/agents")
public class AgentAdminController {

    public record DecisionIn(String action, String reason, String pin) { }

    public record AccountIn(String action) { }

    public record BusinessIn(String action, String reason, String pin, java.math.BigDecimal feePercent, java.math.BigDecimal dailyLimit,
                            java.math.BigDecimal customerFeePercent, java.math.BigDecimal withdrawFeePercent, java.math.BigDecimal cardFeePercent) { }

    public record HoldIn(String accountType, java.math.BigDecimal limit, String pin) { }
    public record BlockIn(String action, String reason, String pin) { }
    public record TakeIn(java.math.BigDecimal amount, String reason, String pin) { }

    public record ContactIn(String fullName, String email, String phone) { }

    private final AgentAdminService service;
    private final UserRepository users;

    public AgentAdminController(AgentAdminService service, UserRepository users) {
        this.service = service;
        this.users = users;
    }

    @GetMapping("/summary")
    public ResponseEntity<Map<String, Object>> summary() {
        admin();
        return ResponseEntity.ok(service.summary());
    }

    @GetMapping
    public ResponseEntity<Map<String, Object>> list(@RequestParam(name = "status", defaultValue = "ALL") String status,
                                                    @RequestParam(name = "q", defaultValue = "") String q,
                                                    @RequestParam(name = "page", defaultValue = "0") int page) {
        admin();
        return ResponseEntity.ok(service.list(status, q, page));
    }

    @GetMapping("/{id}")
    public ResponseEntity<Map<String, Object>> detail(@PathVariable("id") UUID id) {
        admin();
        return ResponseEntity.ok(service.detail(id));
    }

    @GetMapping("/{id}/photo/{kind}")
    public ResponseEntity<Map<String, String>> photo(@PathVariable("id") UUID id, @PathVariable("kind") String kind) {
        return ResponseEntity.ok(service.photo(admin(), id, kind));
    }

    @GetMapping("/{id}/business-document/{docId}")
    public ResponseEntity<Map<String, String>> businessDocument(@PathVariable("id") UUID id, @PathVariable("docId") UUID docId) {
        return ResponseEntity.ok(service.businessDocument(admin(), id, docId));
    }

    @PostMapping("/{id}/decision")
    public ResponseEntity<Map<String, Object>> decide(@PathVariable("id") UUID id, @RequestBody DecisionIn r) {
        return ResponseEntity.ok(service.decide(admin(), id, r.action(), r.reason(), r.pin()));
    }

    /** WAEC pin selling for this agent: action APPROVE, REJECT, SUSPEND or REINSTATE (reason for REJECT and SUSPEND, and the admin PIN). */
    @PostMapping("/{id}/waec")
    public ResponseEntity<Map<String, Object>> waec(@PathVariable("id") UUID id, @RequestBody DecisionIn r) {
        return ResponseEntity.ok(service.waecDecide(admin(), id, r.action(), r.reason(), r.pin()));
    }

    /** Stops (BLOCK) or allows again (UNBLOCK) deposits and withdrawals of this business, with a reason and the admin PIN. */
    @PostMapping("/{id}/business-block")
    public ResponseEntity<Map<String, Object>> businessBlock(@PathVariable("id") UUID id, @RequestBody BlockIn r) {
        return ResponseEntity.ok(service.businessMoneyBlock(admin(), id, r.action(), r.reason(), r.pin()));
    }

    /** Takes an amount from a blocked business wallet to the main account, with the reason (emailed to the owner) and the admin PIN. */
    @PostMapping("/{id}/business-take")
    public ResponseEntity<Map<String, Object>> businessTake(@PathVariable("id") UUID id, @RequestBody TakeIn r) {
        return ResponseEntity.ok(service.businessTakeFunds(admin(), id, r.amount(), r.reason(), r.pin()));
    }

    /** The most this agent's business wallet may hold (SLE, 0 = no limit), with the admin PIN. */
    @PostMapping("/{id}/business-holdlimit")
    public ResponseEntity<Map<String, Object>> businessHoldLimit(@PathVariable("id") UUID id, @RequestBody HoldIn r) {
        return ResponseEntity.ok(service.businessHoldLimit(admin(), id, r.accountType(), r.limit(), r.pin()));
    }

    /** Developer account (business API) of this agent: action APPROVE, REJECT, UPDATE, SUSPEND or REINSTATE (fee percent and daily limit for APPROVE and UPDATE, reason for REJECT and SUSPEND, and the admin PIN). */
    @PostMapping("/{id}/business")
    public ResponseEntity<Map<String, Object>> business(@PathVariable("id") UUID id, @RequestBody BusinessIn r) {
        return ResponseEntity.ok(service.businessDecide(admin(), id, r.action(), r.reason(), r.pin(), r.feePercent(), r.dailyLimit(), r.customerFeePercent(), r.withdrawFeePercent(), r.cardFeePercent()));
    }

    /** action: ACTIVATE, DEACTIVATE, UNLOCK, RESET_LOGIN or VERIFY_EMAIL. */
    @PostMapping("/{id}/account")
    public ResponseEntity<Map<String, Object>> account(@PathVariable("id") UUID id, @RequestBody AccountIn r) {
        return ResponseEntity.ok(service.account(admin(), id, r.action()));
    }

    @PutMapping("/{id}/contact")
    public ResponseEntity<Map<String, Object>> contact(@PathVariable("id") UUID id, @RequestBody ContactIn r) {
        return ResponseEntity.ok(service.contact(admin(), id, r.fullName(), r.email(), r.phone()));
    }

    private User admin() {
        Authentication a = SecurityContextHolder.getContext().getAuthentication();
        if (a == null || !a.isAuthenticated()) throw new SecurityException("Not authenticated");
        User u = users.findById(UUID.fromString((String) a.getPrincipal())).orElseThrow(() -> new SecurityException("User not found"));
        if (!"SUPER_ADMIN".equals(u.getRole()) && !"ADMIN".equals(u.getRole())) throw new SecurityException("Access denied: admins only");
        if (!u.isActive()) throw new SecurityException("Admin account is inactive.");
        return u;
    }
}
