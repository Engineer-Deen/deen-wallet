package com.glr.deenwallet.pawapay;

import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Every country, mobile money provider and currency pawaPay lets us COLLECT money from (active configuration, operation DEPOSIT),
 * with the smallest and largest amount, the decimals and how the payer approves the payment. Cached for ten minutes; if pawaPay
 * cannot be reached the last good list is kept.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AbroadCatalog {

    private static final long TTL_MS = 10 * 60_000L;
    private static final long RETRY_MS = 30_000L;

    /** authType: PROVIDER_AUTH (the payer approves on the phone), PREAUTH (the payer first dials a code and types it here), REDIRECT_AUTH (the payer is sent to the provider's page). */
    public record Option(String country, String countryName, String prefix, String flag, String provider, String providerName,
                         String logo, String currency, BigDecimal min, BigDecimal max, int decimals, String authType) { }

    private final PawaPayClient client;
    private final PawaPayProperties props;

    private volatile List<Option> cache = List.of();
    private volatile long loadedAt = 0L;
    private volatile long retryAfter = 0L;
    private volatile String note = "Not asked yet.";

    /** What pawaPay last answered, in words, so the admin screen can say why the list is empty. */
    public String note() {
        return note;
    }

    private static String snippet(PawaPayResponse r) {
        String t = r.json() == null || r.json().isMissingNode() ? "" : r.json().toString();
        return t.length() > 300 ? t.substring(0, 300) + "..." : t;
    }

    public List<Option> options() {
        if (!props.enabled()) return List.of();
        long now = System.currentTimeMillis();
        if (now - loadedAt < TTL_MS || now < retryAfter) return cache;
        synchronized (this) {
            now = System.currentTimeMillis();
            if (now - loadedAt < TTL_MS || now < retryAfter) return cache;
            try {
                PawaPayResponse r = client.activeConfiguration("DEPOSIT");
                if (r.http() == 200 && r.json().path("countries").isArray()) {
                    cache = List.copyOf(parse(r.json()));
                    loadedAt = System.currentTimeMillis();
                    note = cache.isEmpty()
                            ? "pawaPay answered with " + r.json().path("countries").size() + " countries but none of them can COLLECT money (DEPOSIT) for this account yet. Ask pawaPay to enable collections. Answer: " + snippet(r)
                            : "OK: " + cache.size() + " ways to pay.";
                } else {
                    retryAfter = System.currentTimeMillis() + RETRY_MS;
                    note = "pawaPay answered HTTP " + r.http() + (r.http() == 200 ? " without a country list" : "") + ": " + snippet(r);
                    log.warn("Could not read the pawaPay deposit list: HTTP {} {}", r.http(), snippet(r));
                }
            } catch (RuntimeException e) {
                retryAfter = System.currentTimeMillis() + RETRY_MS;
                note = "pawaPay could not be reached: " + e.getMessage();
                log.warn("Could not read the pawaPay deposit list: {}", e.toString());
            }
            return cache;
        }
    }

    public Optional<Option> find(String provider, String currency) {
        for (Option o : options()) {
            if (o.provider().equals(provider) && o.currency().equals(currency)) return Optional.of(o);
        }
        return Optional.empty();
    }

    /** Forgets the cached list so the next call asks pawaPay again (used by the admin Refresh button). */
    public void forget() {
        loadedAt = 0L;
        retryAfter = 0L;
    }

    // pawaPay's examples show operationTypes both as a list and as an object, so both are read.
    static List<Option> parse(JsonNode root) {
        List<Option> out = new ArrayList<>();
        for (JsonNode c : root.path("countries")) {
            String country = c.path("country").asText("");
            JsonNode dn = c.path("displayName");
            String countryName = dn.isObject() ? dn.path("en").asText(country) : dn.asText(country);
            String prefix = c.path("prefix").asText("").replace("+", "");
            String flag = c.path("flag").asText("");
            for (JsonNode p : c.path("providers")) {
                String provider = p.path("provider").asText("");
                if (provider.isBlank()) continue;
                String providerName = p.path("nameDisplayedToCustomer").asText("");
                if (providerName.isBlank()) providerName = p.path("displayName").asText(provider);
                String logo = p.path("logo").asText("");
                for (JsonNode cur : p.path("currencies")) {
                    JsonNode ops = cur.path("operationTypes");
                    JsonNode dep = null;
                    if (ops.isObject()) {
                        if (ops.has("DEPOSIT")) dep = ops.get("DEPOSIT");
                    } else if (ops.isArray()) {
                        for (JsonNode o : ops) {
                            if ("DEPOSIT".equals(o.path("operationType").asText(""))) dep = o;
                        }
                    }
                    String currency = cur.path("currency").asText("");
                    if (dep == null || !currency.matches("^[A-Z]{3}$") || country.isBlank() || prefix.isBlank()) continue;
                    String dec = dep.path("decimalsInAmount").asText("");
                    int decimals = dec.equals("NONE") ? 0 : dec.equals("ONE_PLACE") ? 1 : dec.equals("THREE_PLACES") ? 3 : 2;
                    String auth = dep.path("authType").asText("");
                    if (auth.isBlank()) auth = cur.path("authType").asText("");
                    if (auth.isBlank()) auth = p.path("authType").asText("PROVIDER_AUTH");
                    out.add(new Option(country, countryName, prefix, flag, provider, providerName, logo, currency,
                            amount(dep.path("minAmount")), amount(dep.path("maxAmount")), decimals, auth));
                }
            }
        }
        out.sort((a, b) -> {
            int n = a.countryName().compareToIgnoreCase(b.countryName());
            return n != 0 ? n : a.providerName().compareToIgnoreCase(b.providerName());
        });
        return out;
    }

    private static BigDecimal amount(JsonNode n) {
        if (n == null || n.isMissingNode() || n.isNull()) return null;
        try {
            BigDecimal v = new BigDecimal(n.asText("").trim());
            return v.signum() > 0 ? v : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
