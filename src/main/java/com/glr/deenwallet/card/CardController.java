package com.glr.deenwallet.card;

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.util.UUID;

/** The customer's side of card payments (needs a signed-in customer). */
@RestController
@RequestMapping("/api/cards")
public class CardController {

    private final CardService service;

    @Value("${app.public-base-url:https://api.deenwallapp.com}")
    private String publicBaseUrl;

    public CardController(CardService service) {
        this.service = service;
    }

    public record TopupRequest(@NotNull UUID cardId, @NotNull @DecimalMin("0.01") BigDecimal usd) { }

    @GetMapping
    public ResponseEntity<CardService.Status> status() {
        return ResponseEntity.ok(service.status(currentUserId()));
    }

    @PostMapping("/link")
    public ResponseEntity<CardService.Started> link() {
        return ResponseEntity.ok(service.startLink(currentUserId(), returnUrl()));
    }

    @PostMapping("/topup")
    public ResponseEntity<CardService.Started> topup(@Valid @RequestBody TopupRequest r) {
        return ResponseEntity.ok(service.startTopup(currentUserId(), r.cardId(), r.usd(), returnUrl()));
    }

    public record PayRequest(@NotNull UUID cardId, @jakarta.validation.constraints.Min(1) long sleMinor) { }

    /** Charge a saved card for a payment the customer is about to make (the amount is in leone cents, what the payment needs in total). */
    @PostMapping("/pay")
    public ResponseEntity<CardService.Started> pay(@Valid @RequestBody PayRequest r) {
        return ResponseEntity.ok(service.startPay(currentUserId(), r.cardId(), r.sleMinor(), returnUrl()));
    }

    @GetMapping("/charges/{id}")
    public ResponseEntity<CardService.ChargeView> charge(@PathVariable("id") UUID id) {
        return ResponseEntity.ok(service.charge(currentUserId(), id));
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> remove(@PathVariable("id") UUID id) {
        service.removeCard(currentUserId(), id);
        return ResponseEntity.noContent().build();
    }

    private String returnUrl() {
        String base = publicBaseUrl == null ? "" : publicBaseUrl.trim().replaceAll("/+$", "");
        return base + "/wallet-return.html";
    }

    private UUID currentUserId() {
        String userId = (String) SecurityContextHolder.getContext().getAuthentication().getPrincipal();
        return UUID.fromString(userId);
    }
}
