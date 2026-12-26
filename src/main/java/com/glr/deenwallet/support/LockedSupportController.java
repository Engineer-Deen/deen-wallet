package com.glr.deenwallet.support;

import com.glr.deenwallet.config.JwtService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;

/**
 * "Contact Support" on the Account Locked screen. A locked customer cannot sign in, so this is the one public way to open a support ticket.
 * It only ever creates a ticket for an account that really is locked or deactivated.
 */
@RestController
@RequestMapping("/api/auth")
public class LockedSupportController {

    public record In(String token, String accountNumber, String fullName, String contact, String message) { }

    private final SupportTicketService service;
    private final JwtService jwt;

    public LockedSupportController(SupportTicketService service, JwtService jwt) {
        this.service = service;
        this.jwt = jwt;
    }

    @PostMapping("/locked-support")
    public ResponseEntity<Map<String, Object>> send(@RequestBody In in) {
        UUID fromSession = null;
        if (in.token() != null && !in.token().isBlank()) {
            try {
                fromSession = UUID.fromString(jwt.extractUserId(in.token()));
            } catch (RuntimeException e) {
                fromSession = null;     // an expired session is fine: the account number or the contact details are used instead
            }
        }
        service.lockedContact(fromSession, in.accountNumber(), in.fullName(), in.contact(), in.message());
        return ResponseEntity.ok(Map.of("ok", true, "message", "Your message was sent to our support team. We will reply to the email or phone number you gave."));
    }
}
