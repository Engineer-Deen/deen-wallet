package com.glr.deenwallet.pawapay;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.UUID;

/**
 * Client for the pawaPay Merchant API v2. Every "initiate" call carries an id we created and saved first (depositId, remittanceId,
 * refundId), so repeating a call is always safe (pawaPay answers DUPLICATE_IGNORED).
 *
 * A normal answer comes back as a PawaPayResponse (HTTP 200 can still say REJECTED - always read status()).
 * Timeouts, network errors and HTTP 5xx throw PawaPayUnavailableException: the outcome is UNKNOWN, so check the status.
 */
@Slf4j
@Service
public class PawaPayClient {

    private final PawaPayProperties props;
    private final ObjectMapper mapper = new ObjectMapper();
    private final RestClient http;

    public PawaPayClient(PawaPayProperties props) {
        this.props = props;
        HttpClient jdk = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(jdk);
        factory.setReadTimeout(Duration.ofSeconds(20));
        String base = props.baseUrl() == null || props.baseUrl().isBlank() ? "https://api.sandbox.pawapay.io" : props.baseUrl();
        this.http = RestClient.builder()
                .requestFactory(factory)
                .baseUrl(base)
                .defaultHeader("Authorization", "Bearer " + (props.apiToken() == null ? "" : props.apiToken()))
                .defaultHeader("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                .defaultHeader("Accept", MediaType.APPLICATION_JSON_VALUE)
                .build();
    }

    // Configuration and status
    public PawaPayResponse activeConfiguration() { return get("/v2/active-conf"); }

    /** Only the routes pawaPay really offers us for one operation: DEPOSIT, REMITTANCE, PAYOUT or REFUND. */
    public PawaPayResponse activeConfiguration(String operationType) { return get("/v2/active-conf?operationType=" + operationType); }

    /** Live status (OPERATIONAL, DELAYED, CLOSED) of every provider we can use, per operation. */
    public PawaPayResponse availability() { return get("/v2/availability"); }

    /** Pre-funded pawaPay wallet balance per country and currency. */
    public PawaPayResponse walletBalances() { return get("/v2/wallet-balances"); }

    // Deposits: collect money from the sender
    /** Amounts are decimal text in the major unit of the currency (not minor units). */
    public PawaPayResponse initiateDeposit(UUID depositId, String provider, String msisdn, String amount, String currency,
                                           String clientReferenceId, String customerMessage) {
        return initiateDeposit(depositId, provider, msisdn, amount, currency, clientReferenceId, customerMessage, null, null, null);
    }

    /**
     * Same, for a payer who is not one of our customers (Receive from Abroad). preAuthorisationCode is the code some providers make the
     * payer get first (PREAUTH); successfulUrl and failedUrl are where a provider that sends the payer to its own page (REDIRECT_AUTH)
     * brings them back to. Each is only sent when given.
     */
    public PawaPayResponse initiateDeposit(UUID depositId, String provider, String msisdn, String amount, String currency,
                                           String clientReferenceId, String customerMessage,
                                           String preAuthorisationCode, String successfulUrl, String failedUrl) {
        ObjectNode b = mapper.createObjectNode();
        b.put("depositId", depositId.toString());
        ObjectNode payer = b.putObject("payer");
        payer.put("type", "MMO");
        ObjectNode acc = payer.putObject("accountDetails");
        acc.put("provider", provider);
        acc.put("phoneNumber", msisdn);
        b.put("amount", amount);
        b.put("currency", currency);
        if (clientReferenceId != null) b.put("clientReferenceId", clientReferenceId);
        if (customerMessage != null) b.put("customerMessage", customerMessage);
        if (preAuthorisationCode != null) b.put("preAuthorisationCode", preAuthorisationCode);
        if (successfulUrl != null) b.put("successfulUrl", successfulUrl);
        if (failedUrl != null) b.put("failedUrl", failedUrl);
        return post("/v2/deposits", b);
    }

    public PawaPayResponse checkDeposit(UUID depositId) { return get("/v2/deposits/" + depositId); }

    // Remittances: send money to the recipient abroad
    /** body = the full request (built by CrossBorderTransferService). */
    public PawaPayResponse initiateRemittance(ObjectNode body) { return post("/v2/remittances", body); }

    public PawaPayResponse checkRemittance(UUID remittanceId) { return get("/v2/remittances/" + remittanceId); }

    // Payouts: local, not cross-border
    /** Only used to check the status of a payout; payouts are not started from this client. */
    public PawaPayResponse checkPayout(UUID payoutId) { return get("/v2/payouts/" + payoutId); }

    // Refunds: give a collected deposit back
    public PawaPayResponse initiateRefund(UUID refundId, UUID depositId, String amount, String currency) {
        ObjectNode b = mapper.createObjectNode();
        b.put("refundId", refundId.toString());
        b.put("depositId", depositId.toString());
        b.put("amount", amount);
        b.put("currency", currency);
        return post("/v2/refunds", b);
    }

    public PawaPayResponse checkRefund(UUID refundId) { return get("/v2/refunds/" + refundId); }

    // HTTP helpers
    private PawaPayResponse get(String path) {
        return call(() -> http.get().uri(path).retrieve().onStatus(s -> true, (rq, rs) -> { }).toEntity(String.class), "GET " + path);
    }

    private PawaPayResponse post(String path, Object body) {
        // The body is serialised here with Jackson 2 and sent as text. Spring's own JSON converter does not
        // handle these Jackson 2 objects and would send an empty body.
        final String json;
        try {
            json = mapper.writeValueAsString(body);
        } catch (Exception e) {
            throw new IllegalStateException("Could not build the pawaPay request", e);
        }
        return call(() -> http.post().uri(path).body(json).retrieve().onStatus(s -> true, (rq, rs) -> { }).toEntity(String.class), "POST " + path);
    }

    private PawaPayResponse call(java.util.function.Supplier<ResponseEntity<String>> request, String what) {
        ResponseEntity<String> res;
        try {
            res = request.get();
        } catch (Exception e) {
            throw new PawaPayUnavailableException("pawaPay " + what + " did not answer: " + e.getClass().getSimpleName(), e);
        }
        int code = res.getStatusCode().value();
        if (code >= 500) {
            throw new PawaPayUnavailableException("pawaPay " + what + " answered HTTP " + code, null);
        }
        JsonNode json;
        try {
            String text = res.getBody();
            json = text == null || text.isBlank() ? mapper.missingNode() : mapper.readTree(text);
        } catch (Exception e) {
            throw new PawaPayUnavailableException("pawaPay " + what + " sent an unreadable answer", e);
        }
        if (code == 401 || code == 403) {
            log.error("pawaPay {} refused: HTTP {} (check PAWAPAY_API_TOKEN and which environment it belongs to)", what, code);
        }
        return new PawaPayResponse(code, json);
    }
}
