package com.glr.deenwallet.pawapay;

import com.fasterxml.jackson.databind.JsonNode;
import com.glr.deenwallet.safety.MoneySafetyService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.*;

/**
 * Checks that pawaPay can really pay a transfer out. Money paid from a customer's DeenWallet balance stays in our Monime account,
 * and the payout is taken from our pre-funded pawaPay wallet of the destination country. Before taking a customer's balance we read
 * the live pawaPay wallet (GET /v2/wallet-balances, cached for 30 seconds) and subtract what wallet-paid transfers still in flight
 * will take. If the rest is not enough, the customer is told at once and nothing is taken. If pawaPay cannot be reached, nothing is
 * blocked, because the automatic refund still protects the customer.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class CrossBorderCapacity {

    // Cache lifetime, wait before retrying after a failed read, and age after which a failed read makes the balance unknown.
    private static final long TTL_MS = 30_000;
    private static final long RETRY_MS = 15_000;
    private static final long STALE_MS = 10 * 60_000;

    private final PawaPayClient client;
    private final PawaPayProperties props;
    private final CrossBorderTransferRepository transfers;
    private final CrossBorderCorridorRepository corridors;
    private final MoneySafetyService safety;
    private final com.glr.deenwallet.kyc.KycLimitService kycLimits;

    record Snapshot(boolean known, Map<String, BigDecimal> balances, long at) { }

    @jakarta.persistence.PersistenceContext
    private jakarta.persistence.EntityManager em;

    private volatile Snapshot snap = new Snapshot(false, Map.of(), 0L);
    private volatile long retryAfter = 0L;

    private static String key(String country, String currency) {
        return country + ":" + currency;
    }

    /** Returns the cached balances, refreshing them when older than the cache lifetime or when force is true. */
    private Snapshot snapshot(boolean force) {
        if (!props.enabled()) return snap;
        long now = System.currentTimeMillis();
        Snapshot s = snap;
        if (!force && (now - s.at() < TTL_MS || now < retryAfter)) return s;
        synchronized (this) {
            s = snap;
            if (!force && (now - s.at() < TTL_MS || now < retryAfter)) return s;
            try {
                PawaPayResponse r = client.walletBalances();
                JsonNode list = r.json() == null ? null : r.json().path("balances");
                if (r.http() == 200 && list != null && list.isArray()) {
                    Map<String, BigDecimal> m = new HashMap<>();
                    for (JsonNode b : list) {
                        String country = b.path("country").asText("");
                        String currency = b.path("currency").asText("");
                        if (country.isBlank() || currency.isBlank()) continue;
                        BigDecimal v;
                        try {
                            v = new BigDecimal(b.path("balance").asText("0"));
                        } catch (NumberFormatException e) {
                            continue;
                        }
                        m.merge(key(country, currency), v, BigDecimal::add);   // wallets of single providers add up
                    }
                    snap = new Snapshot(true, Map.copyOf(m), System.currentTimeMillis());
                } else {
                    failed(s, "HTTP " + r.http());
                }
            } catch (RuntimeException e) {
                failed(s, e.toString());
            }
            return snap;
        }
    }

    private void failed(Snapshot old, String why) {
        retryAfter = System.currentTimeMillis() + RETRY_MS;
        log.warn("Could not read the pawaPay wallet balances: {}", why);
        if (System.currentTimeMillis() - old.at() > STALE_MS) snap = new Snapshot(false, Map.of(), old.at());
    }

    /** What wallet-paid transfers still in flight are going to take out of this pawaPay wallet. */
    private BigDecimal reserved(String country, String currency) {
        BigDecimal v = transfers.walletInFlight(country, currency,
                List.of(CrossBorderStatus.COLLECTED, CrossBorderStatus.REMITTING));
        BigDecimal total = v == null ? BigDecimal.ZERO : v;
        // Agent transfers that went through pawaPay and are not delivered yet also take their money out of this wallet.
        try {
            Object a = em.createNativeQuery("SELECT COALESCE(SUM(receive_amount), 0) FROM agent_abroad_transfers WHERE status = 'REMITTING' AND provider = 'pawapay' AND country = :c AND receive_currency = :cur")
                    .setParameter("c", country).setParameter("cur", currency).getSingleResult();
            if (a != null) total = total.add(new BigDecimal(String.valueOf(a)));
        } catch (RuntimeException e) {
            log.warn("Could not add up the agent transfers in flight: {}", e.toString());
        }
        return total;
    }

    /**
     * Called before a customer's balance is taken. Throws a message for the customer when the pawaPay wallet of that country cannot
     * cover the payout; does nothing when it can, or when pawaPay's balance is not known.
     */
    public void ensure(CrossBorderCorridor c, BigDecimal receiveAmount) {
        Snapshot s = snapshot(false);
        if (!s.known()) return;
        BigDecimal bal = s.balances().get(key(c.getCountry(), c.getCurrency()));
        if (bal == null) return;   // no wallet reported for this country: leave it to pawaPay and the refund
        BigDecimal free = bal.subtract(reserved(c.getCountry(), c.getCurrency()));
        if (free.compareTo(receiveAmount) >= 0) return;
        safety.alertOnce("xbcap:" + c.getCountry() + c.getCurrency(), "XB_CAPACITY",
                "Send Abroad from balance is at its limit: " + c.getCountryName(),
                "A customer could not send " + receiveAmount.toPlainString() + " " + c.getCurrency() + " to " + c.getCountryName()
                        + " from their DeenWallet balance because your pawaPay " + c.getCurrency() + " wallet has only "
                        + free.max(BigDecimal.ZERO).toPlainString() + " free. Add funds to your pawaPay wallet.");
        throw new IllegalStateException("Sending to " + c.getCountryName() + " from your DeenWallet balance is at its limit today. "
                + "Nothing was taken from your balance. Try a smaller amount, or pay with Orange Money from Services > Send Money Abroad.");
    }

    /** For the admin: live pawaPay balance of every country we send to, what is reserved, and whether it is low. */
    public List<Map<String, Object>> view() {
        List<Map<String, Object>> out = new ArrayList<>();
        if (!props.enabled()) return out;
        Snapshot s = snapshot(false);
        if (!s.known()) return out;
        for (Map<String, Object> o : levels(s)) out.add(o);
        return out;
    }

    /** One row per country+currency of an enabled route. Low = cannot cover one transfer of the biggest allowed size (the verified daily limit). */
    private List<Map<String, Object>> levels(Snapshot s) {
        Map<String, BigDecimal> biggest = new TreeMap<>();
        Map<String, String[]> who = new HashMap<>();
        for (CrossBorderCorridor c : corridors.findByEnabledTrueOrderBySortOrderAscCountryNameAscProviderNameAsc()) {
            String k = key(c.getCountry(), c.getCurrency());
            // The biggest transfer a customer can make is the verified (KYC) daily limit, converted at the corridor rate.
            BigDecimal one = BigDecimal.valueOf(kycLimits.verifiedDailyLimitMinor(), 2).multiply(c.getRate());
            biggest.merge(k, one, BigDecimal::max);
            who.put(k, new String[]{c.getCountry(), c.getCurrency(), c.getCountryName()});
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map.Entry<String, BigDecimal> e : biggest.entrySet()) {
            String[] w = who.get(e.getKey());
            BigDecimal bal = s.balances().get(e.getKey());
            if (bal == null) continue;
            BigDecimal res = reserved(w[0], w[1]);
            BigDecimal free = bal.subtract(res);
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("country", w[0]);
            o.put("countryName", w[2]);
            o.put("currency", w[1]);
            o.put("balance", bal);
            o.put("reserved", res);
            o.put("free", free);
            o.put("oneMax", e.getValue());
            o.put("low", free.compareTo(e.getValue()) < 0);
            out.add(o);
        }
        return out;
    }

    /** Every 5 minutes: look at the pawaPay wallets and warn the super admins before a customer runs into the limit. */
    @Scheduled(fixedDelay = 300_000, initialDelay = 120_000)
    public void watch() {
        try {
            if (!props.enabled()) return;
            Snapshot s = snapshot(true);
            if (!s.known()) return;
            for (Map<String, Object> o : levels(s)) {
                if (Boolean.TRUE.equals(o.get("low"))) {
                    safety.alertOnce("xblow:" + o.get("country") + o.get("currency"), "XB_LOW_BALANCE",
                            "pawaPay " + o.get("currency") + " balance is low (" + o.get("countryName") + ")",
                            "Your pawaPay " + o.get("currency") + " wallet has " + o.get("free") + " free, less than one biggest transfer ("
                                    + o.get("oneMax") + "). Add funds, or customers paying from their balance will be told the limit is reached.");
                }
            }
        } catch (RuntimeException e) {
            log.warn("pawaPay balance watch failed: {}", e.toString());
        }
    }
}
