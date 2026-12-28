package com.glr.deenwallet.paylink;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** The customer's app: payment requests from businesses that are waiting for a PIN confirmation. */
@RestController
@RequestMapping("/api/my-wallet/pay-prompts")
public class BusinessPayPromptController {

    private final BusinessWalletPayService service;

    public BusinessPayPromptController(BusinessWalletPayService service) {
        this.service = service;
    }

    public record Approve(@NotBlank @Pattern(regexp = "\\d{4}", message = "Enter your 4-digit PIN") String pin) { }

    @GetMapping
    public ResponseEntity<List<Map<String, Object>>> pending() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.pending(me()));
    }

    @PostMapping("/{id}/approve")
    public ResponseEntity<Map<String, Object>> approve(@PathVariable("id") UUID id, @Valid @RequestBody Approve body) {
        return ResponseEntity.ok(service.approve(me(), id, body.pin()));
    }

    @PostMapping("/{id}/decline")
    public ResponseEntity<Map<String, Object>> decline(@PathVariable("id") UUID id) {
        service.decline(me(), id);
        return ResponseEntity.ok(Map.of("ok", true));
    }

    private UUID me() {
        return UUID.fromString((String) SecurityContextHolder.getContext().getAuthentication().getPrincipal());
    }
}
