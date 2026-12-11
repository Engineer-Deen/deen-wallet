package com.glr.deenwallet.wallet;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.glr.deenwallet.monime.MonimeProperties;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Live, read-only look at the Monime financial accounts that DeenWallet uses: the main account
 * (the one customer payouts are paid from) and the separate WAEC pin payments account.
 *
 * <p>Monime API calls used (API version caph.2025-08-23):
 * <pre>
 *   GET /v1/financial-accounts/{id}?withBalance=true  -> result.balance.available.value (minor units)
 *   GET /v1/financial-transactions?financialAccountId=..&amp;type=credit|debit&amp;limit=..&amp;after=..
 *   GET /v1/payouts/{id}                              -> result.source.transactionReference
 * </pre>
 * Answers are cached for a few seconds so several admins watching the screen do not call Monime too often.
 */
@Component
public class WalletMonimeApi {

    private static final Duration TTL = Duration.ofSeconds(5);
    private static final int MAX_CACHE = 200;

    private final RestClient monime;
    private final MonimeProperties props;
    private final ObjectMapper mapper = new ObjectMapper();
    private final ConcurrentHashMap<String, Cached> cache = new ConcurrentHashMap<>();

    private record Cached(Instant at, String body) { }

    public WalletMonimeApi(RestClient monimeRestClient, MonimeProperties props) {
        this.monime = monimeRestClient;
        this.props = props;
    }

    public boolean configured() {
        String id = props.defaultFinancialAccountId();
        return id != null && !id.isBlank();
    }

    public String accountId() {
        return props.defaultFinancialAccountId();
    }

    /** The separate WAEC pin payments account (read-only here: balance and lists). */
    public boolean waecConfigured() {
        String id = props.waecFinancialAccountId();
        return id != null && !id.isBlank();
    }

    public String waecAccountId() {
        String id = props.waecFinancialAccountId();
        return id == null ? null : id.trim();
    }

    /** The separate DeenWallet Agents account (balance only; agents are paid out of it). */
    public boolean agentConfigured() {
        String id = props.agentFinancialAccountId();
        return id != null && !id.isBlank();
    }

    public String agentAccountId() {
        String id = props.agentFinancialAccountId();
        return id == null ? null : id.trim();
    }

    public long agentAvailableBalance(boolean fresh) {
        return balanceOfAccount(agentAccountId(), fresh);
    }

    /** Available balance in minor units. Throws IllegalStateException with a readable message when Monime cannot answer. */
    public long availableBalance(boolean fresh) {
        return balance(false, fresh);
    }

    /** Available balance of the WAEC account in minor units. */
    public long waecAvailableBalance(boolean fresh) {
        return balance(true, fresh);
    }

    /** Available balance of any one financial account (used to protect customers' money before fees are moved out). */
    public long balanceOfAccount(String accountId, boolean fresh) {
        if (accountId == null || accountId.isBlank()) throw new IllegalStateException("The payment account is not set up on the server.");
        final String acct = accountId.trim();
        String body = get("balance-" + acct, fresh, () -> monime.get()
                .uri(b -> b.path("/v1/financial-accounts/{id}").queryParam("withBalance", true).build(acct))
                .retrieve().body(String.class));
        try {
            JsonNode value = mapper.readTree(body).path("result").path("balance").path("available").path("value");
            if (!value.isNumber()) throw new IllegalStateException("The balance could not be read.");
            return value.asLong();
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("The balance could not be read.");
        }
    }

    // Same parsing as balanceOfAccount, but with a fixed cache key per account (main or WAEC).
    private long balance(boolean waec, boolean fresh) {
        final String acct = accountFor(waec);
        String body = get(waec ? "balance-waec" : "balance", fresh, () -> monime.get()
                .uri(b -> b.path("/v1/financial-accounts/{id}").queryParam("withBalance", true).build(acct))
                .retrieve().body(String.class));
        try {
            JsonNode value = mapper.readTree(body).path("result").path("balance").path("available").path("value");
            if (!value.isNumber()) throw new IllegalStateException("The balance could not be read.");
            return value.asLong();
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("The balance could not be read.");
        }
    }

    /** One page of the account's financial transactions. type is "credit", "debit" or null for both. */
    public JsonNode transactions(String type, String after, int limit) {
        return transactions(type, after, limit, false);
    }

    /** Same as above, for the WAEC account when waec is true. The page size is limited to 1-50. */
    public JsonNode transactions(String type, String after, int limit, boolean waec) {
        final String acct = accountFor(waec);
        String t = "credit".equals(type) || "debit".equals(type) ? type : null;
        int size = Math.max(1, Math.min(limit, 50));
        String key = "tx|" + (waec ? "w" : "m") + "|" + t + "|" + (after == null ? "" : after) + "|" + size;
        String body = get(key, false, () -> monime.get()
                .uri(b -> {
                    b.path("/v1/financial-transactions")
                            .queryParam("financialAccountId", acct)
                            .queryParam("limit", size);
                    if (t != null) b.queryParam("type", t);
                    if (after != null && !after.isBlank()) b.queryParam("after", after);
                    return b.build();
                })
                .retrieve().body(String.class));
        try {
            return mapper.readTree(body);
        } catch (Exception e) {
            throw new IllegalStateException("The transaction list could not be read.");
        }
    }

    /**
     * The financial-transaction reference of a payout (payout.source.transactionReference). It is empty until the
     * payout has been processed. Used to tie a line in the payments / payouts list back to the DeenWallet record.
     */
    public String payoutReference(String payoutId) {
        requireConfigured();
        String body;
        try {
            body = monime.get().uri("/v1/payouts/{id}", payoutId).retrieve().body(String.class);
        } catch (ResourceAccessException e) {
            throw new IllegalStateException("The payment service could not be reached right now.");
        } catch (RestClientResponseException e) {
            throw new IllegalStateException("The payment service refused the request (HTTP " + e.getStatusCode().value() + ").");
        }
        try {
            JsonNode ref = mapper.readTree(body).path("result").path("source").path("transactionReference");
            return ref.isTextual() && !ref.asText().isBlank() ? ref.asText() : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** The account id to read; throws a readable message when that account is not set up. */
    private String accountFor(boolean waec) {
        if (waec) {
            if (!waecConfigured()) throw new IllegalStateException("The WAEC payment account is not set up on the server.");
            return waecAccountId();
        }
        requireConfigured();
        return accountId();
    }

    private void requireConfigured() {
        if (!configured()) {
            throw new IllegalStateException("The payment account is not set up on the server.");
        }
    }

    // Returns the cached body while it is younger than TTL, unless fresh is true. Failures become
    // IllegalStateException with a message that is safe to show to an admin.
    private String get(String key, boolean fresh, java.util.function.Supplier<String> call) {
        Cached c = cache.get(key);
        if (!fresh && c != null && c.at().plus(TTL).isAfter(Instant.now())) return c.body();
        try {
            String body = call.get();
            if (body == null || body.isBlank()) throw new IllegalStateException("The payment service returned an empty answer.");
            if (cache.size() > MAX_CACHE) cache.clear();
            cache.put(key, new Cached(Instant.now(), body));
            return body;
        } catch (ResourceAccessException e) {
            throw new IllegalStateException("The payment service could not be reached right now. Try again in a moment.");
        } catch (RestClientResponseException e) {
            throw new IllegalStateException("The payment service refused the request (HTTP " + e.getStatusCode().value() + ").");
        }
    }
}
