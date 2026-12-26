package com.glr.deenwallet.wallet;

import com.glr.deenwallet.user.User;
import com.glr.deenwallet.user.UserRepository;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotNull;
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

import java.math.BigDecimal;
import java.util.UUID;

/** DeenWallet Cash Out: the customer's side (/api/my-wallet/cashout) and the agent's side (/api/admin/wallet/cashout). */
@RestController
public class CashOutController {

    public record RequestBodyIn(@NotNull @DecimalMin(value = "1.00", message = "Amount must be at least 1.00") @Digits(integer = 12, fraction = 2) BigDecimal amount,
                                String requestId) { }

    public record PayIn(String code, String pin) { }

    public record AgentPayIn(String code, BigDecimal amount, String requestId) { }

    private final CashOutService service;
    private final UserRepository users;

    public CashOutController(CashOutService service, UserRepository users) {
        this.service = service;
        this.users = users;
    }

    @GetMapping("/api/my-wallet/cashout")
    public ResponseEntity<CashOutService.Config> config() {
        return ResponseEntity.ok(service.config(currentUserId()));
    }

    @PostMapping("/api/my-wallet/cashout")
    public ResponseEntity<CashOutService.Open> request(@jakarta.validation.Valid @RequestBody RequestBodyIn r) {
        return ResponseEntity.ok(service.request(currentUserId(), r.amount(), r.requestId()));
    }

    /** Pay-with-agent-code, step 1: the agent's name and business, the fee and the total. Nothing is taken. */
    @GetMapping("/api/my-wallet/cashout/agent/lookup")
    public ResponseEntity<CashOutService.AgentLookup> agentLookup(@RequestParam String code, @RequestParam BigDecimal amount) {
        return ResponseEntity.ok(service.lookupAgentCode(currentUserId(), code, amount));
    }

    /** Pay-with-agent-code, step 2: the app asked for the PIN, then the money goes to the agent's wallet. */
    @PostMapping("/api/my-wallet/cashout/agent/pay")
    public ResponseEntity<CashOutService.AgentPaid> agentPay(@RequestBody AgentPayIn r) {
        return ResponseEntity.ok(service.payAgentCode(currentUserId(), r.code(), r.amount(), r.requestId()));
    }

    @PostMapping("/api/my-wallet/cashout/{id}/cancel")
    public ResponseEntity<java.util.Map<String, Boolean>> cancel(@PathVariable("id") UUID id) {
        service.cancel(currentUserId(), id);
        return ResponseEntity.ok(java.util.Map.of("cancelled", true));
    }

    /** Any admin: the customer and the cash to pay for a code. */
    @GetMapping("/api/admin/wallet/cashout/lookup")
    public ResponseEntity<CashOutService.Lookup> lookup(@RequestParam String code) {
        return ResponseEntity.ok(service.lookup(admin(), code));
    }

    /** Any admin: confirm the cash was paid (admin PIN). */
    @PostMapping("/api/admin/wallet/cashout/pay")
    public ResponseEntity<CashOutService.Paid> pay(@RequestBody PayIn r) {
        return ResponseEntity.ok(service.pay(admin(), r.code(), r.pin()));
    }

    private UUID currentUserId() {
        String userId = (String) SecurityContextHolder.getContext().getAuthentication().getPrincipal();
        return UUID.fromString(userId);
    }

    private User admin() {
        Authentication a = SecurityContextHolder.getContext().getAuthentication();
        if (a == null || !a.isAuthenticated()) throw new SecurityException("Not authenticated");
        User u = users.findById(UUID.fromString((String) a.getPrincipal())).orElseThrow(() -> new SecurityException("User not found"));
        if (!"ADMIN".equals(u.getRole()) && !"SUPER_ADMIN".equals(u.getRole())) throw new SecurityException("Access denied: admin only");
        if (!u.isActive()) throw new SecurityException("Admin account is inactive.");
        return u;
    }
}
