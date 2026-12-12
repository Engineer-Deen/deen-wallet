package com.glr.deenwallet.agent;

import com.glr.deenwallet.auth.TurnstileService;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;

/** DeenWallet Agents: public sign-up and sign-in (/api/agent/auth) and the agent's own record (/api/agent/me). */
@RestController
@RequestMapping("/api/agent")
public class AgentController {

    public record LoginIn(String email, String code) { }
    public record EmailIn(String email, String turnstileToken) { }
    public record ConfirmIn(String email, String code) { }
    public record TokenIn(String refreshToken) { }
    public record RegisterBody(String fullName, String phone, String email, String shopName, String address, String city,
                               String idType, String idNumber, String idFront, String idBack, String selfie, String turnstileToken) { }

    private final AgentService service;
    private final TurnstileService turnstile;

    public AgentController(AgentService service, TurnstileService turnstile) {
        this.service = service;
        this.turnstile = turnstile;
    }

    @PostMapping("/auth/register")
    public ResponseEntity<Map<String, String>> register(@RequestBody RegisterBody b) {
        turnstile.verify(b.turnstileToken());
        service.register(new AgentService.RegisterIn(b.fullName(), b.phone(), b.email(), b.shopName(), b.address(), b.city(),
                b.idType(), b.idNumber(), b.idFront(), b.idBack(), b.selfie()));
        return ResponseEntity.ok(Map.of("message", "Application received. Enter the code we emailed you to confirm your email."));
    }

    @PostMapping("/auth/resend-code")
    public ResponseEntity<Map<String, String>> resend(@RequestBody EmailIn b) {
        service.resendCode(b.email());
        return ResponseEntity.ok(Map.of("message", "If this email is waiting for confirmation, a new code is on its way."));
    }

    @PostMapping("/auth/confirm-email")
    public ResponseEntity<Map<String, String>> confirm(@RequestBody ConfirmIn b) {
        service.confirmEmail(b.email(), b.code());
        return ResponseEntity.ok(Map.of("message", "Email confirmed. You can sign in now."));
    }

    @PostMapping("/auth/email-code")
    public ResponseEntity<Map<String, String>> emailCode(@RequestBody EmailIn b) {
        turnstile.verify(b.turnstileToken());
        service.requestLoginCode(b.email());
        return ResponseEntity.ok(Map.of("message", "If this email belongs to an agent account, a 6-digit code is on its way."));
    }

    @PostMapping("/auth/login")
    public ResponseEntity<AgentService.LoginOut> login(@RequestBody LoginIn b) {
        return ResponseEntity.ok(service.login(b.email(), b.code()));
    }

    @PostMapping("/auth/refresh")
    public ResponseEntity<AgentService.LoginOut> refresh(@RequestBody TokenIn b) {
        return ResponseEntity.ok(service.refresh(b.refreshToken()));
    }

    @PostMapping("/auth/logout")
    public ResponseEntity<Map<String, Boolean>> logout(@RequestBody TokenIn b) {
        service.logout(b.refreshToken());
        return ResponseEntity.ok(Map.of("ok", true));
    }

    @GetMapping("/me")
    public ResponseEntity<Map<String, Object>> me() {
        Authentication a = SecurityContextHolder.getContext().getAuthentication();
        return ResponseEntity.ok(service.me(UUID.fromString(String.valueOf(a.getPrincipal()))));
    }
}
