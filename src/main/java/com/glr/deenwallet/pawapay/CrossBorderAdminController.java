package com.glr.deenwallet.pawapay;

import com.fasterxml.jackson.databind.JsonNode;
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
import java.time.Instant;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Admin "Send abroad" section: the on/off switch, the rate and fees of every route, and the list of transfers.
 * /api/admin/** is already limited to ADMIN / SUPER_ADMIN. Here, an admin needs the Send abroad section, and only a
 * super admin may change the switch, rates and fees.
 */
@RestController
@RequestMapping("/api/admin/cross-border")
@RequiredArgsConstructor
public class CrossBorderAdminController {

    private static final Pattern ISO3 = Pattern.compile("^[A-Z]{3}$");
    private static final Pattern PROVIDER = Pattern.compile("^[A-Z0-9_]{3,40}$");
    private static final Pattern DIAL = Pattern.compile("^[1-9][0-9]{0,4}$");

    private final CrossBorderPricing pricing;
    private final CrossBorderCorridorRepository corridors;
    private final CrossBorderTransferRepository transfers;
    private final CrossBorderTransferService service;
    private final PawaPayProperties props;
    private final PawaPayClient client;
    private final UserRepository users;
    private final CrossBorderAvailability availability;
    private final CrossBorderCapacity capacity;

    @GetMapping("/overview")
    public ResponseEntity<?> overview() {
        superAdmin();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("pawapayConfigured", props.enabled());
        m.put("sandbox", props.sandbox());
        m.put("switchOn", pricing.switchOn());
        m.put("live", pricing.serviceOn());
        List<Map<String, Object>> cs = new ArrayList<>();
        for (CrossBorderCorridor c : corridors.findAllByOrderBySortOrderAscCountryNameAscProviderNameAsc()) {
            Map<String, Object> v = corridorView(c);
            v.put("live", availability.remittance(c.getProvider()));   // what pawaPay says right now
            int[] len = CrossBorderNumbers.length(c.getDialCode());
            v.put("numberMin", len[0]);
            v.put("numberMax", len[1]);
            cs.add(v);
        }
        m.put("corridors", cs);
        List<Map<String, Object>> ts = new ArrayList<>();
        for (CrossBorderTransfer t : transfers.findAllByOrderByCreatedAtDesc(PageRequest.of(0, 40))) ts.add(transferView(t));
        m.put("transfers", ts);
        m.put("walletFunded", walletFunded());
        m.put("pawapayBalances", capacity.view());
        return ResponseEntity.ok(m);
    }

    /**
     * Transfers paid from DeenWallet balances: that money is in the Monime wallet account, not in pawaPay, so the admin must keep
     * the pawaPay balance of each destination currency funded. Returns, per currency, what was sent in the last 24 hours and 7 days.
     */
    private List<Map<String, Object>> walletFunded() {
        List<CrossBorderStatus> counted = List.of(CrossBorderStatus.COLLECTED, CrossBorderStatus.REMITTING, CrossBorderStatus.COMPLETED, CrossBorderStatus.REVIEW);
        Map<String, Map<String, Object>> byCurrency = new TreeMap<>();
        Object[][] windows = {{"24h", Instant.now().minusSeconds(24 * 3600L)}, {"7d", Instant.now().minusSeconds(7 * 24 * 3600L)}};
        for (Object[] w : windows) {
            for (Object[] r : transfers.walletFundedSince((Instant) w[1], counted)) {
                Map<String, Object> o = byCurrency.computeIfAbsent(String.valueOf(r[0]), k -> {
                    Map<String, Object> n = new LinkedHashMap<>();
                    n.put("currency", k);
                    return n;
                });
                o.put("count" + w[0], ((Number) r[1]).longValue());
                o.put("paidSle" + w[0], new BigDecimal(String.valueOf(r[2])));
                o.put("sent" + w[0], new BigDecimal(String.valueOf(r[3])));
            }
        }
        return new ArrayList<>(byCurrency.values());
    }

    /** Find transfers by transaction ID (XB-...), the full id, recipient name or number, or the customer's Orange number. */
    @GetMapping("/transfers")
    public ResponseEntity<?> search(@RequestParam(defaultValue = "") String q) {
        superAdmin();
        String needle = q == null ? "" : q.trim().toLowerCase(Locale.ROOT).replace(" ", "");
        List<Map<String, Object>> out = new ArrayList<>();
        for (CrossBorderTransfer t : transfers.findAllByOrderByCreatedAtDesc(PageRequest.of(0, 1000))) {
            if (!needle.isEmpty()) {
                String hay = (CrossBorderTransferService.reference(t) + " " + t.getId() + " " + t.getRecipientFirstName() + t.getRecipientLastName()
                        + " " + t.getRecipientPhone() + " " + t.getPayerPhone() + " " + t.getDestProvider() + " " + t.getStatus())
                        .toLowerCase(Locale.ROOT).replace(" ", "");
                if (!hay.contains(needle)) continue;
            }
            out.add(transferView(t));
            if (out.size() >= 60) break;
        }
        return ResponseEntity.ok(out);
    }

    public record SwitchRequest(boolean on) { }

    @PostMapping("/switch")
    public ResponseEntity<?> toggle(@RequestBody SwitchRequest r) {
        onlySuperAdmin();
        if (r.on() && !props.enabled()) {
            return ResponseEntity.badRequest().body(Map.of("message", "pawaPay is not switched on in the server settings (PAWAPAY_ENABLED)."));
        }
        pricing.setSwitch(r.on());
        return ResponseEntity.ok(Map.of("switchOn", pricing.switchOn(), "live", pricing.serviceOn()));
    }

    public record CorridorRequest(Long id, String country, String countryName, String dialCode, String provider, String providerName,
                                  String currency, Integer receiveDecimals, BigDecimal rate, BigDecimal feePercent, BigDecimal feeFlat,
                                  Boolean enabled, Integer sortOrder) { }

    /** Creates a route, or updates it when an id is given. Checks every field and rejects a duplicate country and provider. */
    @PostMapping("/corridors")
    public ResponseEntity<?> save(@RequestBody CorridorRequest r) {
        User me = onlySuperAdmin();
        try {
            String country = up(r.country());
            String provider = up(r.provider());
            require(ISO3.matcher(country).matches(), "The country code must be 3 letters, for example GHA.");
            require(PROVIDER.matcher(provider).matches(), "The provider code looks like MTN_MOMO_GHA.");
            require(ISO3.matcher(up(r.currency())).matches(), "The currency code must be 3 letters, for example GHS.");
            require(r.dialCode() != null && DIAL.matcher(r.dialCode().trim()).matches(), "Enter the country calling code, for example 233.");
            require(r.countryName() != null && !r.countryName().isBlank() && r.countryName().trim().length() <= 60, "Enter the country name.");
            require(r.providerName() != null && !r.providerName().isBlank() && r.providerName().trim().length() <= 60, "Enter the provider name.");
            int dec = r.receiveDecimals() == null ? 2 : r.receiveDecimals();
            require(dec >= 0 && dec <= 3, "Decimals must be 0 to 3.");
            BigDecimal rate = r.rate() == null ? BigDecimal.ZERO : r.rate();
            require(rate.signum() >= 0 && rate.compareTo(new BigDecimal("1000000000")) < 0, "The rate is not valid.");
            BigDecimal pct = r.feePercent() == null ? BigDecimal.ZERO : r.feePercent();
            require(pct.signum() >= 0 && pct.compareTo(BigDecimal.valueOf(30)) <= 0, "The percentage fee must be between 0 and 30.");
            BigDecimal flat = r.feeFlat() == null ? BigDecimal.ZERO : r.feeFlat();
            require(flat.signum() >= 0 && flat.scale() <= 2 && flat.compareTo(BigDecimal.valueOf(100000)) <= 0, "The flat fee is not valid.");
            boolean enabled = Boolean.TRUE.equals(r.enabled());
            require(!enabled || rate.signum() > 0, "Set an exchange rate before turning this route on.");

            CrossBorderCorridor c = r.id() == null ? new CrossBorderCorridor() : corridors.findById(r.id()).orElseThrow(() -> new IllegalArgumentException("Route not found."));
            Optional<CrossBorderCorridor> clash = corridors.findByCountryAndProvider(country, provider);
            if (clash.isPresent() && !clash.get().getId().equals(c.getId())) throw new IllegalArgumentException("That country and provider already exist.");
            c.setCountry(country);
            c.setCountryName(r.countryName().trim());
            c.setDialCode(r.dialCode().trim());
            c.setProvider(provider);
            c.setProviderName(r.providerName().trim());
            c.setCurrency(up(r.currency()));
            c.setReceiveDecimals(dec);
            c.setRate(rate);
            c.setFeePercent(pct);
            c.setFeeFlat(flat);
            c.setEnabled(enabled);
            c.setSortOrder(r.sortOrder() == null ? 0 : r.sortOrder());
            c.setUpdatedAt(Instant.now());
            c.setUpdatedBy(me.getEmail());
            return ResponseEntity.ok(corridorView(corridors.save(c)));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("message", e.getMessage()));
        }
    }

    @DeleteMapping("/corridors/{id}")
    public ResponseEntity<?> delete(@PathVariable Long id) {
        onlySuperAdmin();
        corridors.deleteById(id);
        return ResponseEntity.ok(Map.of("deleted", true));
    }

    /** Routes pawaPay says are open for this account. Best effort: a route can also be typed in by hand. */
    @GetMapping("/catalog")
    public ResponseEntity<?> catalog() {
        onlySuperAdmin();
        if (!props.enabled()) return ResponseEntity.badRequest().body(Map.of("message", "pawaPay is not switched on in the server settings."));
        try {
            PawaPayResponse r = client.activeConfiguration("REMITTANCE");   // only what pawaPay really lets us send to
            List<Map<String, Object>> out = new ArrayList<>();
            for (JsonNode c : r.json().path("countries")) {
                for (JsonNode p : c.path("providers")) {
                    for (JsonNode cur : p.path("currencies")) {
                        JsonNode ops = cur.path("operationTypes");
                        if (ops.isObject() && !ops.has("REMITTANCE")) continue;
                        Map<String, Object> o = new LinkedHashMap<>();
                        o.put("country", c.path("country").asText());
                        JsonNode dn = c.path("displayName");
                        o.put("countryName", dn.isObject() ? dn.path("en").asText(c.path("country").asText()) : dn.asText(c.path("country").asText()));
                        o.put("dialCode", c.path("prefix").asText(""));
                        o.put("provider", p.path("provider").asText());
                        o.put("providerName", p.path("displayName").asText(p.path("provider").asText()));
                        o.put("currency", cur.path("currency").asText());
                        JsonNode rem = ops.path("REMITTANCE");
                        String dec = rem.path("decimalsInAmount").asText("");
                        o.put("decimals", dec.equals("NONE") ? 0 : dec.equals("ONE_PLACE") ? 1 : dec.equals("THREE_PLACES") ? 3 : 2);
                        o.put("live", availability.remittance(p.path("provider").asText()));
                        int[] len = CrossBorderNumbers.length(c.path("prefix").asText(""));
                        o.put("numberMin", len[0]);
                        o.put("numberMax", len[1]);
                        out.add(o);
                    }
                }
            }
            return ResponseEntity.ok(out);
        } catch (PawaPayUnavailableException e) {
            return ResponseEntity.status(503).body(Map.of("message", "pawaPay could not be reached."));
        }
    }

    /** Asks pawaPay for the current status of one transfer and moves it forward if possible. */
    @PostMapping("/transfers/{id}/check")
    public ResponseEntity<?> check(@PathVariable UUID id) {
        superAdmin();
        if (!props.enabled()) return ResponseEntity.badRequest().body(Map.of("message", "pawaPay is off."));
        try {
            return ResponseEntity.ok(transferView(service.advance(id)));
        } catch (PawaPayUnavailableException e) {
            return ResponseEntity.status(503).body(Map.of("message", "pawaPay could not be reached."));
        }
    }

    // Response maps for the admin page.
    private static Map<String, Object> corridorView(CrossBorderCorridor c) {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("id", c.getId());
        o.put("country", c.getCountry());
        o.put("countryName", c.getCountryName());
        o.put("dialCode", c.getDialCode());
        o.put("provider", c.getProvider());
        o.put("providerName", c.getProviderName());
        o.put("currency", c.getCurrency());
        o.put("receiveDecimals", c.getReceiveDecimals());
        o.put("rate", c.getRate().stripTrailingZeros().toPlainString());
        o.put("feePercent", c.getFeePercent().stripTrailingZeros().toPlainString());
        o.put("feeFlat", c.getFeeFlat());
        o.put("enabled", c.isEnabled());
        o.put("sortOrder", c.getSortOrder());
        o.put("updatedAt", c.getUpdatedAt());
        o.put("updatedBy", c.getUpdatedBy());
        return o;
    }

    private Map<String, Object> transferView(CrossBorderTransfer t) {
        Map<String, Object> m = new LinkedHashMap<>(service.view(t));
        m.put("recipientName", t.getRecipientFirstName() + " " + t.getRecipientLastName());
        m.put("recipientPhone", t.getRecipientPhone());
        m.put("destProvider", t.getDestProvider());
        m.put("payerPhone", t.getPayerPhone());
        m.put("fxRate", t.getFxRate());
        m.put("total", t.getSendAmount().add(t.getFeeAmount()));
        m.put("customer", users.findById(t.getUserId()).map(u -> u.getFullName() + " · " + u.getPhone()).orElse(null));
        return m;
    }

    /** Same checks as superAdmin(), and additionally the role must be SUPER_ADMIN. */
    private User onlySuperAdmin() {
        User u = superAdmin();
        if (!"SUPER_ADMIN".equals(u.getRole())) throw new SecurityException("Only a super admin can change the switch, rates and fees.");
        return u;
    }

    /** The signed-in admin or super admin; an admin must not have been denied the Send abroad section. */
    private User superAdmin() {
        Authentication a = SecurityContextHolder.getContext().getAuthentication();
        if (a == null || !a.isAuthenticated()) throw new SecurityException("Not authenticated");
        User u = users.findById(UUID.fromString((String) a.getPrincipal())).orElseThrow(() -> new SecurityException("User not found"));
        // A super admin always; an admin only when a super admin has not denied them Send Abroad.
        // AdminSectionAccessFilter also blocks such requests; this check repeats it.
        boolean staff = "SUPER_ADMIN".equals(u.getRole()) || "ADMIN".equals(u.getRole());
        if (!staff || !u.isActive()) throw new SecurityException("Send Abroad is only available to admins.");
        if ("ADMIN".equals(u.getRole()) && AdminSections.parse(u.getDeniedSections()).contains("send-abroad")) {
            throw new SecurityException("You do not have access to Send Abroad. Ask the super admin to give you access.");
        }
        return u;
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new IllegalArgumentException(message);
    }

    private static String up(String s) {
        return s == null ? "" : s.trim().toUpperCase(Locale.ROOT);
    }
}
