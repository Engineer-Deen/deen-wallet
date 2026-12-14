package com.glr.deenwallet.pawapay;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.glr.deenwallet.settings.AppSetting;
import com.glr.deenwallet.settings.AppSettingRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * The exchange rate used for Receive from Abroad: SLE per 1 unit of the payer's currency.
 *
 *   customer rate = market rate x (1 - margin / 100)       or the admin's override rate, exactly as typed
 *
 * The market rate comes from a public rate feed (ABROAD_RATE_URL, default open.er-api.com, USD based) and is refreshed every
 * few hours. A rate is NEVER paused: if the feed fails the last rate stays in use and the admin screen shows how old it is.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AbroadRates {

    static final String MARGIN_KEY = "abroad_margin_default";
    private static final BigDecimal FALLBACK_MARGIN = new BigDecimal("3");
    private static final long REFRESH_EVERY_HOURS = 6;
    /** After this long without a refresh the admin screen warns. */
    public static final long STALE_HOURS = 30;

    private final AbroadRateRepository repo;
    private final AppSettingRepository settings;
    private final AbroadCatalog catalog;
    private final ObjectMapper mapper = new ObjectMapper();

    @Value("${ABROAD_RATE_URL:https://open.er-api.com/v6/latest/USD}")
    private String feedUrl;

    /** Optional AllRatesToday key (env ALLRATES_API_KEY). When set, its live rates are used first; the free feed above fills any gap. */
    @Value("${ALLRATES_API_KEY:}")
    private String allRatesKey;

    private volatile String lastError = null;
    private volatile Instant lastAttempt = null;

    public BigDecimal defaultMargin() {
        return settings.findById(MARGIN_KEY).map(s -> parse(s.getValue())).filter(v -> v != null && v.signum() >= 0 && v.compareTo(BigDecimal.valueOf(50)) < 0)
                .orElse(FALLBACK_MARGIN);
    }

    public void setDefaultMargin(BigDecimal v) {
        if (v == null || v.signum() < 0 || v.compareTo(BigDecimal.valueOf(50)) >= 0) throw new IllegalArgumentException("The margin must be from 0 to less than 50 percent.");
        AppSetting s = settings.findById(MARGIN_KEY).orElseGet(() -> AppSetting.builder().key(MARGIN_KEY).build());
        s.setValue(v.stripTrailingZeros().toPlainString());
        s.setUpdatedAt(Instant.now());
        settings.save(s);
    }

    /** The margin that applies to a currency: its own, or the default. */
    public BigDecimal marginOf(AbroadRate r) {
        return r != null && r.getMarginPercent() != null ? r.getMarginPercent() : defaultMargin();
    }

    /** The rate customers get for a row, or null when there is no usable rate. */
    public BigDecimal effective(AbroadRate r) {
        if (r == null) return null;
        if (r.getOverrideRate() != null && r.getOverrideRate().signum() > 0) return r.getOverrideRate().setScale(8, RoundingMode.HALF_UP);
        if (r.getMarketRate() == null || r.getMarketRate().signum() <= 0) return null;
        BigDecimal factor = BigDecimal.ONE.subtract(marginOf(r).divide(BigDecimal.valueOf(100), 10, RoundingMode.HALF_UP));
        BigDecimal v = r.getMarketRate().multiply(factor).setScale(8, RoundingMode.DOWN);
        return v.signum() > 0 ? v : null;
    }

    /** SLE per 1 unit of the currency that a payer gets right now, or null when no rate is set. */
    public BigDecimal rateFor(String currency) {
        return repo.findById(currency).map(this::effective).orElse(null);
    }

    public List<AbroadRate> all() {
        return repo.findAllByOrderByCurrencyAsc();
    }

    public String lastError() { return lastError; }

    public Instant lastAttempt() { return lastAttempt; }

    /** Admin: margin and override of one currency. A null value clears it (the default margin / the market rate is used again). */
    public AbroadRate setRate(String currency, BigDecimal margin, BigDecimal override, boolean marginGiven, boolean overrideGiven) {
        if (currency == null || !currency.matches("^[A-Z]{3}$")) throw new IllegalArgumentException("Unknown currency.");
        if (marginGiven && margin != null && (margin.signum() < 0 || margin.compareTo(BigDecimal.valueOf(50)) >= 0)) {
            throw new IllegalArgumentException("The margin must be from 0 to less than 50 percent.");
        }
        if (overrideGiven && override != null && (override.signum() <= 0 || override.compareTo(new BigDecimal("1000000000")) > 0)) {
            throw new IllegalArgumentException("The override rate must be above 0.");
        }
        AbroadRate r = repo.findById(currency).orElseGet(() -> {
            AbroadRate n = new AbroadRate();
            n.setCurrency(currency);
            return n;
        });
        if (marginGiven) r.setMarginPercent(margin == null ? null : margin.setScale(3, RoundingMode.HALF_UP));
        if (overrideGiven) r.setOverrideRate(override == null ? null : override.setScale(8, RoundingMode.HALF_UP));
        r.setUpdatedAt(Instant.now());
        return repo.save(r);
    }

    /** Checked every 15 minutes; asks the feed only when a rate is missing or older than six hours. */
    @Scheduled(fixedDelay = 15 * 60_000L, initialDelay = 45_000L)
    public void refreshIfDue() {
        try {
            if (isDue()) refresh();
        } catch (RuntimeException e) {
            log.warn("Rate refresh failed: {}", e.toString());
        }
    }

    // Due when a rate a payer could need is missing or older than six hours; the feed is asked at most every 15 minutes.
    private boolean isDue() {
        Set<String> need = new HashSet<>();
        for (AbroadCatalog.Option o : catalog.options()) need.add(o.currency());
        need.remove("SLE");
        if (need.isEmpty()) return false;
        if (lastAttempt != null && lastAttempt.isAfter(Instant.now().minus(Duration.ofMinutes(14)))) return false;
        Instant old = Instant.now().minus(Duration.ofHours(REFRESH_EVERY_HOURS));
        Set<String> fresh = new HashSet<>();
        for (AbroadRate r : repo.findAll()) {
            if (r.getMarketRate() != null && r.getFetchedAt() != null && r.getFetchedAt().isAfter(old)) fresh.add(r.getCurrency());
        }
        return !fresh.containsAll(need);
    }

    /** Reads the feed and stores a market rate for every pawaPay currency (and every currency already listed). Returns how many were updated. */
    public synchronized int refresh() {
        lastAttempt = Instant.now();
        try {
            // Units of each currency per 1 USD. The free feed gives the base; AllRatesToday (when a key is set) replaces what it has.
            java.util.Map<String, BigDecimal> perUsdMap = new java.util.HashMap<>();
            Set<String> ask = new HashSet<>();
            for (AbroadCatalog.Option o : catalog.options()) ask.add(o.currency());
            for (AbroadRate r : repo.findAll()) ask.add(r.getCurrency());
            ask.add("SLE");
            ask.remove("USD");
            String used = "";
            try {
                readOpenFeed(perUsdMap);
                used = "free feed";
            } catch (Exception e) {
                log.warn("The free rate feed could not be read: {}", e.toString());
            }
            if (allRatesKey != null && !allRatesKey.isBlank()) {
                try {
                    int n = readAllRates(perUsdMap, ask);
                    if (n > 0) used = "AllRatesToday" + (used.isEmpty() ? "" : " + free feed");
                } catch (Exception e) {
                    log.warn("AllRatesToday could not be read, using the free feed: {}", e.toString());
                }
            }
            if (perUsdMap.isEmpty()) throw new IllegalStateException("No rate feed could be read");
            BigDecimal sle = perUsdMap.get("SLE");
            if (sle == null) {
                BigDecimal sll = perUsdMap.get("SLL");
                if (sll != null) sle = sll.divide(BigDecimal.valueOf(1000), 8, RoundingMode.HALF_UP);   // 1 SLE = 1000 old leones
            }
            if (sle == null) throw new IllegalStateException("The rate feed has no Sierra Leone rate");
            Set<String> wanted = new HashSet<>();
            for (AbroadCatalog.Option o : catalog.options()) wanted.add(o.currency());
            for (AbroadRate r : repo.findAll()) wanted.add(r.getCurrency());
            wanted.remove("SLE");
            Instant now = Instant.now();
            int updated = 0;
            for (String cur : wanted) {
                BigDecimal perUsd = "USD".equals(cur) ? BigDecimal.ONE : perUsdMap.get(cur);
                if (perUsd == null) continue;
                BigDecimal market = sle.divide(perUsd, 8, RoundingMode.HALF_UP);
                if (market.signum() <= 0) continue;
                AbroadRate row = repo.findById(cur).orElseGet(() -> {
                    AbroadRate n = new AbroadRate();
                    n.setCurrency(cur);
                    return n;
                });
                row.setMarketRate(market);
                row.setFetchedAt(now);
                row.setUpdatedAt(now);
                repo.save(row);
                updated++;
            }
            lastError = null;
            log.info("Receive from Abroad rates refreshed: {} currencies (from {})", updated, used);
            return updated;
        } catch (Exception e) {
            lastError = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            log.warn("Could not refresh the Receive from Abroad rates: {}", e.toString());
            return 0;
        }
    }

    /** The free USD-based feed: fills the map with units of each currency per 1 USD. */
    private void readOpenFeed(java.util.Map<String, BigDecimal> out) throws Exception {
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NORMAL).build();
        HttpResponse<String> res = http.send(HttpRequest.newBuilder(URI.create(feedUrl)).timeout(Duration.ofSeconds(12)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        if (res.statusCode() != 200) throw new IllegalStateException("The rate feed answered HTTP " + res.statusCode());
        JsonNode root = mapper.readTree(res.body());
        JsonNode rates = root.has("rates") ? root.get("rates") : root.path("conversion_rates");
        java.util.Iterator<String> names = rates.fieldNames();
        while (names.hasNext()) {
            String code = names.next();
            BigDecimal v = unit(rates, code);
            if (v != null) out.put(code, v);
        }
    }

    /**
     * AllRatesToday: one request (one call of the monthly quota) for every currency needed. Its value replaces the free feed's, unless the two differ
     * by more than 25 percent, which is treated as a bad reading and skipped. Returns how many currencies were taken from it.
     */
    private int readAllRates(java.util.Map<String, BigDecimal> out, Set<String> codes) throws Exception {
        if (codes.isEmpty()) return 0;
        String url = "https://allratestoday.com/api/v1/rates?source=USD&target=" + String.join(",", new java.util.TreeSet<>(codes));
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        HttpResponse<String> res = http.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(12))
                .header("Authorization", "Bearer " + allRatesKey.trim()).header("Accept", "application/json").GET().build(), HttpResponse.BodyHandlers.ofString());
        if (res.statusCode() != 200) throw new IllegalStateException("AllRatesToday answered HTTP " + res.statusCode());
        JsonNode arr = mapper.readTree(res.body());
        if (!arr.isArray()) throw new IllegalStateException("AllRatesToday gave an unexpected answer");
        int taken = 0;
        for (JsonNode n : arr) {
            String target = n.path("target").asText("");
            JsonNode rate = n.path("rate");
            if (target.isEmpty() || !rate.isNumber()) continue;
            BigDecimal v = rate.decimalValue();
            if (v.signum() <= 0) continue;
            BigDecimal old = out.get(target);
            if (old != null && old.signum() > 0) {
                BigDecimal ratio = v.divide(old, 6, RoundingMode.HALF_UP);
                if (ratio.compareTo(new BigDecimal("0.75")) < 0 || ratio.compareTo(new BigDecimal("1.25")) > 0) {
                    log.warn("AllRatesToday {} differs by more than 25% from the free feed; skipped", target);
                    continue;
                }
            }
            out.put(target, v);
            taken++;
        }
        return taken;
    }

    private static BigDecimal unit(JsonNode rates, String code) {
        JsonNode n = rates.path(code);
        if (!n.isNumber()) return null;
        BigDecimal v = n.decimalValue();
        return v.signum() > 0 ? v : null;
    }

    private static BigDecimal parse(String s) {
        try {
            return new BigDecimal(s.trim());
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** For tests and the admin screen: the row of a currency. */
    public Optional<AbroadRate> row(String currency) {
        return repo.findById(currency);
    }
}
