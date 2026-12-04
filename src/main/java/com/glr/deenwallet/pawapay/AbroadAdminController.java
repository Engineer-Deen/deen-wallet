package com.glr.deenwallet.pawapay;

import com.glr.deenwallet.admin.AdminSections;
import com.glr.deenwallet.user.User;
import com.glr.deenwallet.user.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * Admin "Receive Abroad": switch, margin and rates, which providers are open, and the payments. /api/admin/** already needs an admin;
 * here the admin also needs the Receive Abroad section, and only a super admin may change anything.
 */
@RestController
@RequestMapping("/api/admin/abroad")
@RequiredArgsConstructor
public class AbroadAdminController {

    private final AbroadService service;
    private final AbroadRates rates;
    private final AbroadCatalog catalog;
    private final AbroadPaymentRepository payments;
    private final PawaPayProperties props;
    private final CrossBorderAvailability availability;
    private final UserRepository users;
    private final AbroadFunds fundsService;
    private final AbroadFundMoveRepository moveRepo;

    @GetMapping("/overview")
    public ResponseEntity<Map<String, Object>> overview() {
        staff();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("pawapayConfigured", props.enabled());
        m.put("sandbox", props.sandbox());
        m.put("switchOn", service.switchOn());
        m.put("live", service.serviceOn());
        m.put("defaultMargin", rates.defaultMargin().stripTrailingZeros().toPlainString());
        m.put("limits", service.limits());
        m.put("catalogNote", catalog.options().isEmpty() ? catalog.note() : null);
        m.put("rateError", rates.lastError());
        m.put("rateAttempt", rates.lastAttempt());

        Set<String> used = new TreeSet<>();
        for (AbroadCatalog.Option o : catalog.options()) used.add(o.currency());
        Map<String, AbroadRate> have = new HashMap<>();
        for (AbroadRate r : rates.all()) have.put(r.getCurrency(), r);
        used.addAll(have.keySet());
        Instant stale = Instant.now().minus(Duration.ofHours(AbroadRates.STALE_HOURS));
        List<Map<String, Object>> rows = new ArrayList<>();
        for (String cur : used) {
            AbroadRate r = have.get(cur);
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("currency", cur);
            o.put("market", r == null || r.getMarketRate() == null ? null : r.getMarketRate().stripTrailingZeros().toPlainString());
            o.put("margin", r == null || r.getMarginPercent() == null ? null : r.getMarginPercent().stripTrailingZeros().toPlainString());
            o.put("marginUsed", rates.marginOf(r).stripTrailingZeros().toPlainString());
            o.put("override", r == null || r.getOverrideRate() == null ? null : r.getOverrideRate().stripTrailingZeros().toPlainString());
            BigDecimal eff = rates.effective(r);
            o.put("effective", eff == null ? null : eff.stripTrailingZeros().toPlainString());
            o.put("fetchedAt", r == null ? null : r.getFetchedAt());
            o.put("stale", r != null && r.getOverrideRate() == null && (r.getFetchedAt() == null || r.getFetchedAt().isBefore(stale)));
            rows.add(o);
        }
        m.put("rates", rows);

        Set<String> off = service.offProviders();
        List<Map<String, Object>> provs = new ArrayList<>();
        for (AbroadCatalog.Option o : catalog.options()) {
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("country", o.country());
            p.put("countryName", o.countryName());
            p.put("provider", o.provider());
            p.put("providerName", o.providerName());
            p.put("currency", o.currency());
            p.put("min", o.min() == null ? null : o.min().toPlainString());
            p.put("max", o.max() == null ? null : o.max().toPlainString());
            p.put("authType", o.authType());
            p.put("live", availability.deposit(o.provider()));
            p.put("off", off.contains(o.provider()));
            provs.add(p);
        }
        m.put("providers", provs);

        List<Map<String, Object>> totals = new ArrayList<>();
        for (Object[] row : payments.completedSince(Instant.EPOCH)) {
            Map<String, Object> t = new LinkedHashMap<>();
            t.put("currency", row[0]);
            t.put("count", row[1]);
            t.put("sent", row[2] == null ? "0" : new BigDecimal(row[2].toString()).stripTrailingZeros().toPlainString());
            t.put("creditedMinor", ((Number) row[3]).longValue());
            totals.add(t);
        }
        m.put("totals", totals);
        m.put("pending", payments.countByStatus(AbroadPayment.PENDING));
        m.put("review", payments.countByStatus(AbroadPayment.REVIEW));
        return ResponseEntity.ok(m);
    }

    @GetMapping("/payments")
    public ResponseEntity<List<Map<String, Object>>> list(@RequestParam(required = false) Integer limit) {
        staff();
        int size = limit == null ? 100 : Math.max(1, Math.min(limit, 500));
        List<AbroadPayment> rows = payments.findAllByOrderByCreatedAtDesc(PageRequest.of(0, size));
        Map<UUID, String> names = new HashMap<>();
        for (AbroadPayment p : rows) {
            names.computeIfAbsent(p.getUserId(), id -> users.findById(id).map(User::getFullName).orElse("-"));
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (AbroadPayment p : rows) {
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("id", p.getId());
            o.put("status", p.getStatus());
            o.put("receiver", names.get(p.getUserId()));
            o.put("senderName", p.getSenderName());
            o.put("senderPhone", p.getPayerPhone());
            o.put("country", p.getCountry());
            o.put("provider", p.getProvider());
            o.put("sendAmount", p.getSendAmount().toPlainString());
            o.put("sendCurrency", p.getSendCurrency());
            o.put("rate", p.getRate().stripTrailingZeros().toPlainString());
            o.put("receiveMinor", p.getReceiveMinor());
            o.put("depositStatus", p.getDepositStatus());
            o.put("failureCode", p.getFailureCode());
            o.put("createdAt", p.getCreatedAt());
            o.put("completedAt", p.getCompletedAt());
            out.add(o);
        }
        return ResponseEntity.ok(out);
    }

    /** Asks pawaPay for the real status of one payment and moves it forward. */
    @PostMapping("/payments/{id}/check")
    public ResponseEntity<?> check(@PathVariable UUID id) {
        superAdmin();
        if (!props.enabled()) return ResponseEntity.badRequest().body(Map.of("message", "pawaPay is off."));
        AbroadPayment p = service.advance(id);
        if (p == null) return ResponseEntity.notFound().build();
        return ResponseEntity.ok(Map.of("status", p.getStatus()));
    }

    /** The money behind the link: credited, moved in by hand, still to move, and what the Monime wallet account really holds. Plus the log of moves. */
    @GetMapping("/funds")
    public ResponseEntity<Map<String, Object>> funds() {
        staff();
        Map<String, Object> m = fundsService.summary();
        List<AbroadFundMove> rows = moveRepo.findAllByOrderByCreatedAtDesc(PageRequest.of(0, 100));
        Map<UUID, String> names = new HashMap<>();
        List<Map<String, Object>> list = new ArrayList<>();
        for (AbroadFundMove mv : rows) {
            names.computeIfAbsent(mv.getCreatedBy(), id -> users.findById(id).map(User::getFullName).orElse("-"));
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("id", mv.getId());
            o.put("amountMinor", mv.getAmountMinor());
            o.put("sourceCurrency", mv.getSourceCurrency());
            o.put("sourceAmount", mv.getSourceAmount() == null ? null : mv.getSourceAmount().toPlainString());
            o.put("reference", mv.getReference());
            o.put("note", mv.getNote());
            o.put("by", names.get(mv.getCreatedBy()));
            o.put("createdAt", mv.getCreatedAt());
            list.add(o);
        }
        m.put("moves", list);
        return ResponseEntity.ok(m);
    }

    public record MoveRequest(BigDecimal amount, String sourceCurrency, BigDecimal sourceAmount, String reference, String note) { }

    /** Writes down money that was put into the Monime wallet account by hand. */
    @PostMapping("/funds/moves")
    public ResponseEntity<?> addMove(@RequestBody MoveRequest b) {
        User u = superAdmin();
        if (b == null) throw new IllegalArgumentException("Enter the amount.");
        fundsService.record(u.getId(), b.amount(), b.sourceCurrency(), b.sourceAmount(), b.reference(), b.note());
        return ResponseEntity.ok(Map.of("ok", true));
    }

    public record SwitchRequest(Boolean on) { }

    @PutMapping("/switch")
    public ResponseEntity<?> setSwitch(@RequestBody SwitchRequest b) {
        superAdmin();
        if (b == null || b.on() == null) return ResponseEntity.badRequest().body(Map.of("message", "Choose on or off."));
        service.setSwitch(b.on());
        return ResponseEntity.ok(Map.of("switchOn", b.on()));
    }

    public record LimitsRequest(BigDecimal perPayment, BigDecimal perDay, BigDecimal perMonth) { }

    /** What one customer can receive through the link: per payment, per day, per month (SLE). Empty = no limit. */
    @PutMapping("/limits")
    public ResponseEntity<?> setLimits(@RequestBody LimitsRequest b) {
        superAdmin();
        if (b == null) throw new IllegalArgumentException("Enter the limits.");
        service.setLimits(b.perPayment(), b.perDay(), b.perMonth());
        return ResponseEntity.ok(service.limits());
    }

    public record MarginRequest(BigDecimal margin) { }

    @PutMapping("/margin")
    public ResponseEntity<?> setMargin(@RequestBody MarginRequest b) {
        superAdmin();
        rates.setDefaultMargin(b == null ? null : b.margin());
        return ResponseEntity.ok(Map.of("defaultMargin", rates.defaultMargin().stripTrailingZeros().toPlainString()));
    }

    /** A field that is left out is not changed; a field sent as null is cleared. */
    @PutMapping("/rates/{currency}")
    public ResponseEntity<?> setRate(@PathVariable String currency, @RequestBody Map<String, Object> b) {
        superAdmin();
        boolean m = b.containsKey("margin");
        boolean o = b.containsKey("override");
        rates.setRate(currency, m ? decimal(b.get("margin")) : null, o ? decimal(b.get("override")) : null, m, o);
        return ResponseEntity.ok(Map.of("ok", true));
    }

    @PostMapping("/rates/refresh")
    public ResponseEntity<?> refresh() {
        superAdmin();
        catalog.forget();
        int n = rates.refresh();
        return ResponseEntity.ok(Map.of("updated", n, "error", rates.lastError() == null ? "" : rates.lastError()));
    }

    public record ProvidersRequest(List<String> off) { }

    @PutMapping("/providers")
    public ResponseEntity<?> setProviders(@RequestBody ProvidersRequest b) {
        superAdmin();
        service.setOffProviders(b == null || b.off() == null ? List.of() : b.off());
        return ResponseEntity.ok(Map.of("off", service.offProviders()));
    }

    private static BigDecimal decimal(Object v) {
        if (v == null) return null;
        String s = v.toString().trim();
        if (s.isEmpty()) return null;
        try {
            return new BigDecimal(s);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("That is not a number.");
        }
    }

    private User staff() {
        Authentication a = SecurityContextHolder.getContext().getAuthentication();
        if (a == null || !a.isAuthenticated()) throw new SecurityException("Not authenticated");
        User u = users.findById(UUID.fromString((String) a.getPrincipal())).orElseThrow(() -> new SecurityException("User not found"));
        boolean admin = "SUPER_ADMIN".equals(u.getRole()) || "ADMIN".equals(u.getRole());
        if (!admin || !u.isActive()) throw new SecurityException("Receive Abroad is only available to admins.");
        if ("ADMIN".equals(u.getRole()) && AdminSections.parse(u.getDeniedSections()).contains("abroad")) {
            throw new SecurityException("You do not have access to Receive Abroad. Ask the super admin to give you access.");
        }
        return u;
    }

    private User superAdmin() {
        User u = staff();
        if (!"SUPER_ADMIN".equals(u.getRole())) throw new SecurityException("Only a super admin can change this.");
        return u;
    }
}
