package com.glr.deenwallet.crypto;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * HoneyCoin (crypto on-ramp): the customer pays with mobile money and HoneyCoin sends USDT/USDC to their wallet.
 * Settings (all in deenwallet.env): HONEYCOIN_PUBLIC_KEY, HONEYCOIN_API_KEY, HONEYCOIN_SANDBOX (default true: set false only
 * for real money), HONEYCOIN_API_BASE, HONEYCOIN_CRYPTO_BASE, HONEYCOIN_AUTH_URL (optional override).
 * Written from HoneyCoin's published docs; the response shapes are read leniently. Verify against the sandbox before go-live.
 */
@Service
public class HoneyCoinClient {

    private static final Logger log = LoggerFactory.getLogger(HoneyCoinClient.class);
    private final ObjectMapper mapper = new ObjectMapper();

    @Value("${HONEYCOIN_PUBLIC_KEY:}")
    private String publicKey;
    @Value("${HONEYCOIN_API_KEY:}")
    private String apiKey;
    @Value("${HONEYCOIN_SANDBOX:true}")
    private boolean sandbox;
    @Value("${HONEYCOIN_API_BASE:https://api-v2.honeycoin.app/api}")
    private String apiBase;
    @Value("${HONEYCOIN_CRYPTO_BASE:https://crypto.honeycoin.app/api}")
    private String cryptoBase;
    @Value("${HONEYCOIN_AUTH_URL:}")
    private String authUrl;

    private volatile RestClient http;
    // Cached bearer token and the time (epoch millis) until which it may be reused.
    private String token;
    private long tokenUntil;

    /** A failed call. definite = the provider clearly refused it (so nothing was started); otherwise the outcome is unknown. */
    public static class HoneyCoinException extends RuntimeException {
        private final int status;
        private final boolean definite;

        public HoneyCoinException(int status, String message, boolean definite) {
            super(message);
            this.status = status;
            this.definite = definite;
        }

        public int status() { return status; }
        public boolean definite() { return definite; }
    }

    /** What the provider says about one on-ramp. state is PENDING, SUCCESSFUL or FAILED. */
    public record ProviderTx(String transactionId, String state, String cryptoAmount, String chainTxId, String failureReason, boolean charged) { }

    /** A started off-ramp: the one-off address the customer sends to, the exact amount and when the address stops working. */
    public record OfframpStart(String transactionId, String address, String expectedAmount, long expiresAtMs) { }

    /** HoneyCoin's own record of an off-ramp. state is SUCCESSFUL, FAILED or PENDING. */
    public record OfframpTx(String state, String depositTxId, String refundTxId, String failureReason,
                            String externalReference, String type, String asset, String chain, String amount, String expectedAmount, String account) { }

    public boolean configured() {
        return publicKey != null && !publicKey.isBlank() && apiKey != null && !apiKey.isBlank();
    }

    public boolean sandbox() { return sandbox; }

    private static String trim(String s) { return s == null ? "" : s.replaceAll("/+$", ""); }

    private String b2b() { return trim(apiBase) + (sandbox ? "/sandbox/b2b" : "/b2b"); }

    private String minting() { return trim(cryptoBase) + (sandbox ? "/sandbox/minting" : "/minting"); }

    private RestClient client() {
        RestClient c = http;
        if (c == null) {
            HttpClient jdk = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
            JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(jdk);
            factory.setReadTimeout(Duration.ofSeconds(20));
            c = RestClient.builder().requestFactory(factory).build();
            http = c;
        }
        return c;
    }

    private synchronized String token() {
        long now = System.currentTimeMillis();
        if (token != null && now < tokenUntil) return token;
        String url = authUrl == null || authUrl.isBlank() ? b2b() + "/auth/generate-bearer-token" : authUrl.trim();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("publicKey", publicKey);
        JsonNode r = call(HttpMethod.POST, url, body, false);
        String t = findToken(r);
        if (t == null) throw new HoneyCoinException(-1, "No token in the provider's sign-in response", false);
        token = t;
        tokenUntil = now + 50L * 60_000L;   // tokens last 1 hour; renew after 50 minutes
        return t;
    }

    private synchronized void forgetToken() { token = null; tokenUntil = 0; }

    private static String findToken(JsonNode r) {
        String[][] paths = {{"data", "token"}, {"token"}, {"data", "bearerToken"}, {"bearerToken"},
                {"data", "accessToken"}, {"accessToken"}, {"data", "access_token"}, {"access_token"}};
        for (String[] p : paths) {
            JsonNode n = r;
            for (String k : p) n = n == null ? null : n.get(k);
            if (n != null && n.isTextual() && !n.asText().isBlank()) return n.asText();
        }
        JsonNode d = r.get("data");
        return d != null && d.isTextual() && !d.asText().isBlank() ? d.asText() : null;
    }

    /**
     * Sends one request. Errors are mapped to HoneyCoinException: a 4xx answer other than 408 and 429 is "definite"
     * (the provider refused it); timeouts, 5xx and unreadable answers leave the outcome unknown.
     */
    private JsonNode call(HttpMethod method, String url, Object body, boolean authed) {
        return call(method, url, body, authed, null);
    }

    private JsonNode call(HttpMethod method, String url, Object body, boolean authed, String idempotencyKey) {
        try {
            RestClient.RequestBodySpec spec = client().method(method).uri(URI.create(url))
                    .contentType(MediaType.APPLICATION_JSON).accept(MediaType.APPLICATION_JSON);
            if (authed) spec = spec.header("Authorization", "Bearer " + token());
            else spec = spec.header("api-key", apiKey);
            if (idempotencyKey != null) spec = spec.header("X-Idempotency-Key", idempotencyKey);   // 16-255 chars of A-Z a-z 0-9 _ -
            if (body != null) spec = spec.body(body);
            String raw = spec.retrieve().body(String.class);
            return raw == null || raw.isBlank() ? mapper.createObjectNode() : mapper.readTree(raw);
        } catch (RestClientResponseException e) {
            int s = e.getStatusCode().value();
            if (s == 401 && authed) forgetToken();
            boolean definite = s >= 400 && s < 500 && s != 408 && s != 429;
            String text = e.getResponseBodyAsString();
            log.warn("HoneyCoin {} {} answered HTTP {}: {}", method, url, s, redact(text));
            throw new HoneyCoinException(s, "HoneyCoin answered HTTP " + s, definite);
        } catch (ResourceAccessException e) {
            throw new HoneyCoinException(0, "HoneyCoin could not be reached: " + e.getMessage(), false);
        } catch (JsonProcessingException e) {
            throw new HoneyCoinException(-1, "HoneyCoin sent an unreadable answer", false);
        }
    }

    /** Provider answers can echo what we sent: keep them out of the log as far as possible (no full phone or account numbers, no tokens or keys). */
    private static String redact(String text) {
        if (text == null) return "";
        String t = text.length() > 300 ? text.substring(0, 300) : text;
        t = t.replaceAll("eyJ[A-Za-z0-9_-]{8,}(\\.[A-Za-z0-9_-]+){0,2}", "[token]");            // bearer / JWT style tokens
        t = t.replaceAll("(?i)(\"(?:api[-_]?key|public[-_]?key|secret|token|authorization)\"\\s*:\\s*\")[^\"]*", "$1[hidden]");
        t = t.replaceAll("\\+?\\d{7,}", "[number]");                                          // phone and account numbers
        return t;
    }

    /** Authenticated call that signs in again once if the token was refused. */
    private JsonNode authed(HttpMethod method, String url, Object body) {
        return authed(method, url, body, null);
    }

    private JsonNode authed(HttpMethod method, String url, Object body, String idempotencyKey) {
        try {
            return call(method, url, body, true, idempotencyKey);
        } catch (HoneyCoinException e) {
            if (e.status() != 401) throw e;
            return call(method, url, body, true, idempotencyKey);
        }
    }

    /**
     * Starts an on-ramp: the customer is charged by mobile money, then the stablecoin is sent to the wallet.
     * senderAmount is in whole leones (SLE), not minor units. The reference is sent as the provider's external reference.
     * Returns the provider's transaction id.
     */
    public String createOnramp(double senderAmount, String asset, String chain, String address, String phoneDigits,
                               String operatorId, String reference, String email) {
        Map<String, Object> charge = new LinkedHashMap<>();
        charge.put("phoneNumber", phoneDigits);
        charge.put("momoOperatorId", operatorId);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("senderAmount", senderAmount);
        body.put("senderCurrency", "SLE");
        body.put("receiverCurrency", asset);
        body.put("chain", chain);
        body.put("receiverAddress", address);
        body.put("method", "momo");
        body.put("chargeDetails", charge);
        body.put("externalReference", reference);
        if (email != null && !email.isBlank()) body.put("email", email);
        JsonNode r = authed(HttpMethod.POST, minting() + "/onramp", body);
        JsonNode ok = r.get("success");
        if (ok != null && ok.isBoolean() && !ok.asBoolean()) {
            throw new HoneyCoinException(400, "HoneyCoin refused the request", true);
        }
        JsonNode id = r.path("data").path("transactionId");
        if (id.isMissingNode() || id.asText().isBlank()) id = r.path("transactionId");
        if (id.isMissingNode() || id.asText().isBlank()) throw new HoneyCoinException(-1, "HoneyCoin did not return a transaction id", false);
        return id.asText();
    }

    /**
     * Starts an off-ramp: the customer sends senderAmount of the coin to the returned address and HoneyCoin pays leones to the
     * mobile money number. senderAmount is the coin amount (not leones).
     */
    public OfframpStart createOfframp(double senderAmount, String asset, String chain, String operatorId, String phoneDigits,
                                      String accountName, String reference, String email, String refundAddress) {
        Map<String, Object> payout = new LinkedHashMap<>();
        payout.put("accountName", accountName);
        payout.put("accountNumber", phoneDigits);
        payout.put("code", operatorId);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("senderAmount", senderAmount);
        body.put("senderCurrency", asset);
        body.put("receiverCurrency", "SLE");
        body.put("country", "SL");
        body.put("chain", chain);
        body.put("destination", "MoMo");
        body.put("payoutMethod", payout);
        body.put("externalReference", reference);
        if (email != null && !email.isBlank()) body.put("email", email);
        if (refundAddress != null && !refundAddress.isBlank()) body.put("refundAddress", refundAddress);
        JsonNode r = authed(HttpMethod.POST, minting() + "/offramp", body);
        JsonNode ok = r.get("success");
        if (ok != null && ok.isBoolean() && !ok.asBoolean()) throw new HoneyCoinException(400, "HoneyCoin refused the request", true);
        JsonNode d = r.has("data") && r.get("data").isObject() ? r.get("data") : r;
        String id = d.path("transactionId").asText("");
        String address = d.path("address").asText("");
        if (id.isBlank() || address.isBlank()) throw new HoneyCoinException(-1, "HoneyCoin did not return a deposit address", false);
        String expected = d.path("expectedAmount").isMissingNode() || d.path("expectedAmount").isNull() ? null : d.path("expectedAmount").asText(null);
        long exp = d.path("expiresAt").asLong(0);
        if (exp > 0 && exp < 100_000_000_000L) exp = exp * 1000;   // seconds -> milliseconds
        return new OfframpStart(id, address, expected, exp);
    }

    /**
     * Looks an off-ramp up by OUR reference (HoneyCoin accepts the external reference where a transaction id goes), used after a lost or
     * timed-out reply so the same withdrawal is never created twice. Returns null ONLY when HoneyCoin answers 404 (no such transaction).
     * Everything else is "unknown" and is thrown so the caller leaves the order alone and retries: a 400 or any other error (it can mean a
     * request or sign-in problem), an unreadable or unexpected answer, or a record without a recognised deposit-address field.
     */
    public OfframpStart findOfframp(String reference) {
        JsonNode r;
        try {
            r = authed(HttpMethod.GET, b2b() + "/transactions/" + URLEncoder.encode(reference, StandardCharsets.UTF_8), null);
        } catch (HoneyCoinException e) {
            if (e.status() == 404) return null;   // the only answer that means "HoneyCoin has no such transaction"
            throw e;
        }
        JsonNode d = r.has("data") && r.get("data").isObject() ? r.get("data") : r;
        String id = d.path("transactionId").asText("");
        if (id.isBlank()) id = d.path("id").asText("");
        if (id.isBlank()) throw new HoneyCoinException(-1, "HoneyCoin answered the lookup without a transaction", false);
        String address = d.path("address").asText("");
        if (address.isBlank()) address = d.path("depositAddress").asText("");
        // Only a well-formed address is accepted: anything else is not shown to a customer.
        if (!address.matches("^0x[0-9a-fA-F]{40}$")) throw new HoneyCoinException(-2, "HoneyCoin's record has no recognisable deposit address", false);
        JsonNode ea = d.path("expectedAmount");
        String expected = ea.isMissingNode() || ea.isNull() ? null : ea.asText(null);
        long exp = d.path("expiresAt").asLong(0);
        if (exp > 0 && exp < 100_000_000_000L) exp = exp * 1000;
        return new OfframpStart(id, address, expected, exp);
    }

    /** Reads the provider's own record of an off-ramp. SUCCESSFUL only when the provider says so; a refund is shown only once it has a hash. */
    public OfframpTx getOfframp(String transactionId) {
        JsonNode r = authed(HttpMethod.GET, b2b() + "/transactions/" + URLEncoder.encode(transactionId, StandardCharsets.UTF_8), null);
        JsonNode d = r.has("data") && r.get("data").isObject() ? r.get("data") : r;
        String status = d.path("status").asText("").toLowerCase();
        String charge = d.path("chargeStatus").asText("").toLowerCase();
        String payout = d.path("payoutStatus").asText("").toLowerCase();
        // Paid out only when HoneyCoin says so and no other stage it reports (charge, payout) is still open or failed.
        String state;
        if (status.equals("failed") || charge.equals("failed") || payout.equals("failed")) state = "FAILED";
        else if (status.equals("successful") && (charge.isEmpty() || charge.equals("successful")) && (payout.isEmpty() || payout.equals("successful"))) state = "SUCCESSFUL";
        else state = "PENDING";
        String dep = d.path("txId").isMissingNode() || d.path("txId").isNull() ? null : d.path("txId").asText(null);
        String ref = d.path("refundTransactionHash").isMissingNode() || d.path("refundTransactionHash").isNull() ? null : d.path("refundTransactionHash").asText(null);
        String why = d.path("failureReason").isMissingNode() || d.path("failureReason").isNull() ? null : d.path("failureReason").asText(null);
        return new OfframpTx(state, dep, ref, why, text(d, "externalReference"), text(d, "type"),
                text(d, "senderCurrency"), text(d, "chain"), text(d, "senderAmount"), text(d, "expectedAmount"),
                // phoneNumber is the field in HoneyCoin's documented transaction example; a nested beneficiary field is not accepted until the sandbox confirms it.
                first(text(d.path("payoutMethod"), "accountNumber"), text(d, "accountNumber"), text(d, "phoneNumber")));
    }

    private static String text(JsonNode n, String field) {
        JsonNode v = n == null ? null : n.get(field);
        return v == null || v.isNull() || v.isObject() || v.isArray() || v.asText("").isBlank() ? null : v.asText();
    }

    private static String first(String... values) {
        for (String v : values) if (v != null) return v;
        return null;
    }

    /** Reads the provider's own record of an on-ramp. SUCCESSFUL only when both the status and the charge status say so. */
    public ProviderTx getTransaction(String transactionId) {
        JsonNode r = authed(HttpMethod.GET, b2b() + "/transactions/" + URLEncoder.encode(transactionId, StandardCharsets.UTF_8), null);
        JsonNode d = r.has("data") ? r.get("data") : r;
        String status = d.path("status").asText("").toLowerCase();
        String charge = d.path("chargeStatus").asText("").toLowerCase();
        String state;
        if (status.equals("failed") || charge.equals("failed")) state = "FAILED";
        else if (status.equals("successful") && charge.equals("successful")) state = "SUCCESSFUL";
        else state = "PENDING";
        String crypto = d.path("cryptoAmount").isMissingNode() ? null : d.path("cryptoAmount").asText(null);
        String tx = d.path("txId").isMissingNode() ? null : d.path("txId").asText(null);
        String why = d.path("failureReason").isMissingNode() ? null : d.path("failureReason").asText(null);
        return new ProviderTx(transactionId, state, crypto, tx, why, charge.equals("successful"));
    }

    /** Indicative rate between leones and a stablecoin, or null when unavailable. Never used to move money. */
    public Double fxRate(String asset) {
        try {
            // HoneyCoin's current rate call (GET /b2b/utilities/rates). It takes 3-letter codes, so USDT and USDC are priced as 1 USD.
            JsonNode r = authed(HttpMethod.GET, trim(apiBase) + "/b2b/utilities/rates?from=USD&to=SLE", null);
            JsonNode d = r.has("data") ? r.get("data") : r;
            for (String k : new String[]{"conversionRate", "rate", "exchangeRate", "price"}) {
                JsonNode n = d.get(k);
                if (n != null && n.isNumber() && n.asDouble() > 0) return n.asDouble();
                if (n != null && n.isTextual()) {
                    try { double v = Double.parseDouble(n.asText()); if (v > 0) return v; } catch (NumberFormatException ignore) { }
                }
            }
        } catch (RuntimeException e) {
            log.debug("HoneyCoin rate unavailable: {}", e.toString());
        }
        return null;
    }

    /** A customer deposit wallet at HoneyCoin: its id and the on-chain address. */
    public record WalletAddress(String walletId, String address) { }

    private String wallets() { return trim(cryptoBase) + (sandbox ? "/sandbox/wallets" : "/wallets"); }

    /** First non-empty text value among the given field names (top level only), or null. */
    public static String firstText(JsonNode n, String... fields) {
        if (n == null) return null;
        for (String f : fields) {
            String v = text(n, f);
            if (v != null) return v;
        }
        return null;
    }

    /** Opens a new wallet (one deposit address) on a network, e.g. MATIC for Polygon. */
    public WalletAddress createWallet(String chain) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("chain", chain);
        JsonNode r = authed(HttpMethod.POST, wallets() + "/addresses", body);
        JsonNode d = r.has("data") ? r.get("data") : r;
        String id = firstText(d, "id", "walletId");
        String address = firstText(d, "address");
        if (id == null || address == null || !validWalletAddress(chain, address)) {
            throw new HoneyCoinException(-1, "HoneyCoin's wallet answer has no recognisable id and address", false);
        }
        return new WalletAddress(id, address);
    }

    /** Solana addresses are 32-44 base58 characters, Tron addresses start with T (34 characters), all others are 0x + 40 hex. */
    static boolean validWalletAddress(String chain, String address) {
        if ("SOLANA".equalsIgnoreCase(chain)) return address.matches("^[1-9A-HJ-NP-Za-km-z]{32,44}$");
        if ("TRON".equalsIgnoreCase(chain)) return address.matches("^T[1-9A-HJ-NP-Za-km-z]{33}$");
        return address.matches("^0x[0-9a-fA-F]{40}$");
    }

    /** Asks HoneyCoin to call webhookUrl when the wallet receives money. */
    public void subscribeWallet(String walletId, String chain, String webhookUrl) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("walletId", walletId);
        body.put("chain", chain);
        body.put("webhookUrl", webhookUrl);
        authed(HttpMethod.POST, wallets() + "/subscriptions", body);
    }

    /** The wallet's latest transactions (deposits and sends), newest first as HoneyCoin returns them. */
    public java.util.List<JsonNode> walletTransactions(String walletId, int limit) {
        JsonNode r = authed(HttpMethod.GET, wallets() + "/transactions?walletId=" + URLEncoder.encode(walletId, StandardCharsets.UTF_8) + "&limit=" + limit, null);
        JsonNode d = r.has("data") ? r.get("data") : r;
        if (d != null && !d.isArray()) {
            for (String k : new String[]{"transactions", "items", "results"}) {
                if (d.has(k) && d.get(k).isArray()) { d = d.get(k); break; }
            }
        }
        java.util.List<JsonNode> out = new java.util.ArrayList<>();
        if (d != null && d.isArray()) d.forEach(out::add);
        return out;
    }

    /** HoneyCoin's record of a transfer out of a customer wallet. */
    public record WalletTransfer(String transactionId, String hash) { }

    /**
     * Sends a token from a customer wallet to an address. A refusal is "definite" (nothing was sent); a timeout or an answer we cannot read
     * is not, because the transfer may have gone out.
     */
    public WalletTransfer transfer(String walletId, String to, java.math.BigDecimal amount, String token, String chain, String idempotencyKey) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("walletId", walletId);
        body.put("to", to);
        body.put("amount", amount);
        body.put("token", token);
        body.put("chain", chain);
        JsonNode r = authed(HttpMethod.POST, wallets() + "/transactions/transfer", body, idempotencyKey);
        JsonNode d = r.has("data") ? r.get("data") : r;
        String id = firstText(d, "transactionId", "id");
        String hash = firstText(d, "transactionHash", "txHash", "hash");
        if (id == null && hash == null) throw new HoneyCoinException(-1, "HoneyCoin's transfer answer has no transaction id", false);
        return new WalletTransfer(id, hash);
    }
}
