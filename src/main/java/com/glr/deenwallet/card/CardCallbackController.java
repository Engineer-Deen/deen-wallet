package com.glr.deenwallet.card;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** LEOGC calls this after every card payment (form-encoded, signed). Public, but every call is checked against its signature. */
@RestController
@RequestMapping("/api/v1/webhooks/leogc")
public class CardCallbackController {

    private final CardService service;

    public CardCallbackController(CardService service) {
        this.service = service;
    }

    @PostMapping
    public ResponseEntity<String> callback(@RequestParam Map<String, String> params) {
        return service.onCallback(params) ? ResponseEntity.ok("OK") : ResponseEntity.status(400).body("Invalid signature");
    }
}
