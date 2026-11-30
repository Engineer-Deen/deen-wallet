package com.glr.deenwallet.monime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.glr.deenwallet.transaction.TransactionService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.security.MessageDigest;
import java.util.Map;

/**
 * Receives Monime webhooks (payment codes, checkout sessions, payouts) and passes them to the transaction logic.
 * Each event is checked by signature and handled once, using an event key to skip duplicates.
 */
@Slf4j
@RestController
@RequestMapping("/api/v1/webhooks")
@RequiredArgsConstructor
public class WebhookController {
    private static final String HEADER = "Monime-Signature";

    private final WebhookSignatureVerifier verifier;
    private final TransactionService tx;
    private final ObjectMapper mapper = new ObjectMapper();
    private final WebhookEventRepository events;
    private final com.glr.deenwallet.userwallet.UserWalletService userWallet;

    @PostMapping("/monime")
    public ResponseEntity<Map<String, Object>> receive(
            HttpServletRequest req,
            @RequestHeader(value = HEADER, required = false) String sig
    ) throws Exception {
        byte[] raw = req.getInputStream().readNBytes(1_000_001);
        if (raw.length > 1_000_000) {
            return ResponseEntity.status(413).body(Map.of("error", "Payload too large"));
        }
        if (!verifier.isValid(raw, sig)) {
            return ResponseEntity.badRequest().body(Map.of("error", "Invalid signature"));
        }

        JsonNode payload = mapper.readTree(raw);
        String name = payload.path("event").path("name").asText(null);
        String resource = payload.path("data").path("id").asText(null);
        if (name == null || resource == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "Missing event name or resource id"));
        }

        String eventId = payload.path("id").asText(null);
        if (eventId == null || eventId.isBlank()) eventId = payload.path("event").path("id").asText(null);
        if (eventId == null || eventId.isBlank()) eventId = sha256(raw);

        String key = eventId + ":" + name;
        if (events.existsByEventKey(key)) {
            return ResponseEntity.ok(Map.of("success", true, "duplicate", true));
        }

        String reason = extractFailureReason(payload);

        // Process the financial state change before recording the webhook as handled.
        // If the database or provider call fails, the request fails and Monime retries.
        // Recording the event first would acknowledge an event whose financial work had not finished.
        switch (name) {
            case "payment_code.processed" -> {
                recordPayer(payload, resource);
                // A paid mobile money top-up code credits the customer's balance; any other code is a transfer, as before.
                if (!userWallet.onPaymentCodeProcessed(resource)) tx.handlePaymentCodeProcessed(resource);
            }
            case "payment_code.completed" -> {
                recordPayer(payload, resource);
                if (!userWallet.onPaymentCodeProcessed(resource)) tx.handlePaymentCodeCompleted(resource);
            }
            case "checkout_session.completed" -> {
                // A paid wallet top-up page credits the customer's balance; any other page is a transfer, as before.
                if (!userWallet.onCheckoutCompleted(resource)) tx.handlePaymentCodeCompleted(MonimeClient.CHECKOUT_PREFIX + resource);
            }
            case "payment_code.failed", "payment_code.expired", "payment_code.canceled" -> {
                if (!userWallet.onPaymentCodeEnded(resource)) tx.handlePaymentCodeFailed(resource, reason);
            }
            case "payout.completed" -> tx.handlePayoutCompleted(resource);
            case "payout.failed", "payout.rejected", "payout.canceled" ->
                    tx.handlePayoutFailed(resource, reason);
            default -> log.info("Ignoring unhandled webhook event: {}", name);
        }

        try {
            events.save(WebhookEvent.builder()
                    .eventKey(key)
                    .eventName(name)
                    .resourceId(resource)
                    .build());
        } catch (org.springframework.dao.DataIntegrityViolationException duplicate) {
            // Another concurrent delivery completed the same event. The
            // financial handlers are idempotent, so this is safe to acknowledge.
            log.debug("Concurrent duplicate Monime webhook {}", key);
        }

        return ResponseEntity.ok(Map.of("success", true));
    }

    /** A paid payment code names the number that paid; it is saved on transfers made without a paying number. Best effort: never fails the event. */
    private void recordPayer(JsonNode payload, String paymentCodeId) {
        try {
            JsonNode channel = payload.path("data").path("processedPaymentData").path("channelData");
            String account = channel.path("accountId").asText(null);
            if (account == null || account.isBlank()) return;
            tx.recordPayerFromProvider(paymentCodeId, channel.path("providerId").asText(null), account);
        } catch (RuntimeException e) {
            log.warn("Could not save the paying number for payment code {}: {}", paymentCodeId, e.toString());
        }
    }

    private String extractFailureReason(JsonNode payload) {
        String[] paths = {
                "/data/reason",
                "/data/failureReason",
                "/data/failure_reason",
                "/data/error/message",
                "/data/error/reason",
                "/data/statusReason",
                "/data/status_reason",
                "/error/message",
                "/error/reason"
        };
        for (String path : paths) {
            JsonNode node = payload.at(com.fasterxml.jackson.core.JsonPointer.compile(path));
            if (node.isTextual() && !node.asText().isBlank()) return cleanReason(node.asText());
        }
        return null;
    }

    private String cleanReason(String reason) {
        String clean = reason.trim().replaceAll("\\s+", " ");
        return clean.length() > 1000 ? clean.substring(0, 1000) : clean;
    }

    private String sha256(byte[] bytes) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
        StringBuilder result = new StringBuilder();
        for (byte b : digest) result.append(String.format("%02x", b));
        return result.toString();
    }
}