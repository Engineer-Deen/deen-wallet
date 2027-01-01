package com.glr.deenwallet.agent;

import com.glr.deenwallet.user.User;
import com.glr.deenwallet.user.UserRepository;
import jakarta.servlet.http.HttpServletRequest;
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

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** The Developer account and business wallet of the Agents app (/api/agent/business). Agents only. */
@RestController
@RequestMapping("/api/agent/business")
public class BusinessController {

    public record ApplyIn(String businessName, String businessType, String website, String description, String purpose, String expectedVolume,
                          String signedName, boolean accepted, String agreementVersion) { }

    public record KeyIn(String pin, String label, boolean test) { }

    public record DocIn(String name, String data) { }

    public record LinkIn(String title, java.math.BigDecimal amount) { }

    public record IpIn(String pin, String ip, String note) { }

    public record WithdrawIn(String method, String providerId, String destination, java.math.BigDecimal amount, String pin) { }

    public record WebhookIn(String pin, String url, boolean rotate) { }

    private final BusinessService service;
    private final BusinessDocumentService docs;
    private final BusinessApiKeyService keys;
    private final BusinessDepositService deposits;
    private final BusinessWebhookService webhooks;
    private final BusinessWithdrawalService businessWithdrawals;
    private final AgentWalletService agentWallet;
    private final UserRepository users;
    private final BusinessIpBlockService ipBlocks;
    private final com.glr.deenwallet.paylink.PaymentRequestService links;

    public BusinessController(BusinessService service, BusinessApiKeyService keys, BusinessDepositService deposits, BusinessWebhookService webhooks,
                              BusinessWithdrawalService businessWithdrawals, AgentWalletService agentWallet, UserRepository users,
                              BusinessIpBlockService ipBlocks, com.glr.deenwallet.paylink.PaymentRequestService links, BusinessDocumentService docs) {
        this.docs = docs;
        this.links = links;
        this.ipBlocks = ipBlocks;
        this.businessWithdrawals = businessWithdrawals;
        this.service = service;
        this.keys = keys;
        this.deposits = deposits;
        this.webhooks = webhooks;
        this.agentWallet = agentWallet;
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

    /** The business papers (certificate and so on) this agent added to the application. */
    @GetMapping("/documents")
    public ResponseEntity<List<Map<String, Object>>> documents() {
        return ResponseEntity.ok(docs.list(me().getId()));
    }

    @PostMapping("/documents")
    public ResponseEntity<List<Map<String, Object>>> addDocument(@RequestBody DocIn r) {
        return ResponseEntity.ok(docs.add(me().getId(), r.name(), r.data()));
    }

    @GetMapping("/documents/{id}")
    public ResponseEntity<Map<String, String>> document(@PathVariable("id") UUID id) {
        return ResponseEntity.ok(docs.file(me().getId(), id));
    }

    @PostMapping("/documents/{id}/remove")
    public ResponseEntity<List<Map<String, Object>>> removeDocument(@PathVariable("id") UUID id) {
        return ResponseEntity.ok(docs.remove(me().getId(), id));
    }

    /** The IP addresses this business has blocked from using its keys. */
    @GetMapping("/ip-blocks")
    public ResponseEntity<Map<String, Object>> ipBlocks() {
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("data", ipBlocks.list(me().getId()));
        return ResponseEntity.ok(m);
    }

    @PostMapping("/ip-blocks")
    public ResponseEntity<Map<String, Object>> blockIp(@RequestBody IpIn r) {
        User u = me();
        agentWallet.checkPin(u.getId(), r.pin());
        return ResponseEntity.ok(ipBlocks.add(u.getId(), r.ip(), r.note()));
    }

    @PostMapping("/ip-blocks/{id}/remove")
    public ResponseEntity<Map<String, Object>> unblockIp(@PathVariable UUID id, @RequestBody IpIn r) {
        User u = me();
        agentWallet.checkPin(u.getId(), r.pin());
        ipBlocks.remove(u.getId(), id);
        return ResponseEntity.ok(Map.of("removed", true));
    }

    /** The Account ID and the API address shown under Developer. */
    @GetMapping("/credentials")
    public ResponseEntity<Map<String, Object>> credentials() {
        return ResponseEntity.ok(keys.credentials(me().getId()));
    }

    /** What a withdrawal would cost the business (usually nothing). */
    @GetMapping("/withdraw/quote")
    public ResponseEntity<Map<String, Object>> withdrawQuote(@org.springframework.web.bind.annotation.RequestParam("amount") java.math.BigDecimal amount) {
        return ResponseEntity.ok(businessWithdrawals.quote(me().getId(), amount));
    }

    /** The agent's API keys (never the keys themselves, only their first characters). */
    @GetMapping("/keys")
    public ResponseEntity<Map<String, Object>> listKeys() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("data", keys.list(me().getId()));
        return ResponseEntity.ok(m);
    }

    /** Makes a live key. The PIN is checked first. The full key is in this answer only. */
    @PostMapping("/keys")
    public ResponseEntity<Map<String, Object>> createKey(@RequestBody KeyIn r) {
        User u = me();
        agentWallet.checkPin(u.getId(), r.pin());
        return ResponseEntity.ok(keys.create(u.getId(), r.label(), r.test()));
    }

    @PostMapping("/keys/{id}/revoke")
    public ResponseEntity<Map<String, Object>> revokeKey(@PathVariable UUID id, @RequestBody KeyIn r) {
        User u = me();
        agentWallet.checkPin(u.getId(), r.pin());
        keys.revoke(u.getId(), id);
        return ResponseEntity.ok(Map.of("revoked", true));
    }

    /** The webhook address and the delivery log. */
    @GetMapping("/webhook")
    public ResponseEntity<Map<String, Object>> webhook() {
        return ResponseEntity.ok(webhooks.view(me().getId()));
    }

    @PostMapping("/webhook")
    public ResponseEntity<Map<String, Object>> saveWebhook(@RequestBody WebhookIn r) {
        User u = me();
        agentWallet.checkPin(u.getId(), r.pin());
        return ResponseEntity.ok(webhooks.setUrl(u.getId(), r.url()));
    }

    /** The signing secret. The PIN is checked first. */
    @PostMapping("/webhook/secret")
    public ResponseEntity<Map<String, Object>> webhookSecret(@RequestBody WebhookIn r) {
        User u = me();
        agentWallet.checkPin(u.getId(), r.pin());
        return ResponseEntity.ok(Map.of("secret", webhooks.secret(u.getId(), r.rotate())));
    }

    /** Totals for the Developer events dashboard (days: 1, 7 or 30). */
    @GetMapping("/webhook/summary")
    public ResponseEntity<Map<String, Object>> webhookSummary(@RequestParam(defaultValue = "7") int days) {
        return ResponseEntity.ok(webhooks.summary(me().getId(), days));
    }

    @GetMapping("/webhook/events")
    public ResponseEntity<Map<String, Object>> webhookEvents(@RequestParam(defaultValue = "10") int limit, @RequestParam(defaultValue = "0") int offset,
                                                             @RequestParam(defaultValue = "") String type, @RequestParam(defaultValue = "") String status) {
        return ResponseEntity.ok(webhooks.events(me().getId(), limit, offset, type, status));
    }

    @GetMapping("/webhook/events/{id}")
    public ResponseEntity<Map<String, Object>> webhookEvent(@PathVariable String id) {
        return ResponseEntity.ok(webhooks.event(me().getId(), id));
    }

    @PostMapping("/webhook/events/{id}/resend")
    public ResponseEntity<Map<String, Object>> webhookResend(@PathVariable String id) {
        webhooks.resend(me().getId(), id);
        return ResponseEntity.ok(Map.of("queued", true));
    }

    @PostMapping("/webhook/test")
    public ResponseEntity<Map<String, Object>> webhookTest() {
        webhooks.sendTest(me().getId());
        return ResponseEntity.ok(Map.of("queued", true));
    }

    /** Withdraws from the business wallet to mobile money or a bank. The PIN is checked inside. */
    @PostMapping("/withdraw")
    public ResponseEntity<Map<String, Object>> withdraw(@RequestBody WithdrawIn r) {
        return ResponseEntity.ok(businessWithdrawals.withdraw(me(), r.method(), r.providerId(), r.destination(), r.amount(), r.pin()));
    }

    private static Map<String, Object> pageOf(List<Map<String, Object>> rows, int limit) {
        int n = Math.max(1, Math.min(100, limit));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("data", rows.size() > n ? rows.subList(0, n) : rows);
        m.put("hasMore", rows.size() > n);
        return m;
    }

    @GetMapping("/withdrawals")
    public ResponseEntity<Map<String, Object>> withdrawals(@RequestParam(name = "limit", defaultValue = "20") int limit,
                                                           @RequestParam(name = "offset", defaultValue = "0") int offset) {
        return ResponseEntity.ok(pageOf(businessWithdrawals.page(me().getId(), limit, offset), limit));
    }

    @GetMapping("/deposits")
    public ResponseEntity<Map<String, Object>> deposits(@RequestParam(name = "limit", defaultValue = "30") int limit,
                                                        @RequestParam(name = "offset", defaultValue = "0") int offset) {
        return ResponseEntity.ok(pageOf(deposits.page(me().getId(), limit, offset), limit));
    }

    @GetMapping("/deposits/{id}")
    public ResponseEntity<Map<String, Object>> deposit(@PathVariable String id) {
        try {
            return ResponseEntity.ok(deposits.get(me().getId(), id, true));
        } catch (BusinessDepositService.ApiException e) {
            throw new IllegalArgumentException(e.getMessage());
        }
    }

    /** "Get paid" links: reusable payment pages of this business. */
    @GetMapping("/links")
    public ResponseEntity<Map<String, Object>> links() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("data", links.businessLinks(me().getId()));
        return ResponseEntity.ok(m);
    }

    @PostMapping("/links")
    public ResponseEntity<Map<String, Object>> createLink(@RequestBody LinkIn r) {
        return ResponseEntity.ok(links.createBusinessLink(me().getId(), r.title(), r.amount()));
    }

    @PostMapping("/links/{id}/close")
    public ResponseEntity<Map<String, Object>> closeLink(@PathVariable UUID id) {
        return ResponseEntity.ok(links.closeBusinessLink(me().getId(), id));
    }

    private User me() {
        Authentication a = SecurityContextHolder.getContext().getAuthentication();
        if (a == null || !a.isAuthenticated()) throw new SecurityException("Not authenticated");
        User u = users.findById(UUID.fromString(String.valueOf(a.getPrincipal()))).orElseThrow(() -> new SecurityException("User not found"));
        if (!"AGENT".equals(u.getRole()) || !u.isActive()) throw new SecurityException("Access denied");
        return u;
    }
}
