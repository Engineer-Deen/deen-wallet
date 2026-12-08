package com.glr.deenwallet.crypto;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** HoneyCoin tells us a crypto wallet received money. The secret is part of the address (set when the wallet subscription is made). */
@RestController
@RequestMapping("/api/v1/webhooks")
public class HoneyCoinWalletWebhookController {

    private final CryptoAccountService accounts;
    private final ObjectMapper mapper = new ObjectMapper();

    public HoneyCoinWalletWebhookController(CryptoAccountService accounts) {
        this.accounts = accounts;
    }

    @PostMapping("/honeycoin-wallet/{secret}")
    public ResponseEntity<Map<String, Object>> receive(@PathVariable String secret, @RequestBody String raw) {
        JsonNode body;
        try {
            body = mapper.readTree(raw == null ? "" : raw);
        } catch (Exception e) {
            return ResponseEntity.badRequest().body(Map.of("error", "Unreadable body"));
        }
        try {
            accounts.handleWebhook(secret, body);
        } catch (SecurityException e) {
            return ResponseEntity.status(401).body(Map.of("error", "Invalid signature"));
        }
        return ResponseEntity.ok(Map.of("success", true));
    }
}
