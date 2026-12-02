package com.glr.deenwallet.auth;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import lombok.*;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

/**
 * Public and customer-facing authentication endpoints under /api/auth: registration, email
 * confirmation, login, token refresh, logout, biometric login, and the password and PIN recovery flows.
 */
@Slf4j
@RestController
@RequestMapping("/api/auth")
@RequiredArgsConstructor
public class AuthController {

    private final AuthService authService;
    private final BiometricService biometricService;
    private final TurnstileService turnstile;

    @PostMapping("/register")
    public ResponseEntity<Void> register(
            @Valid @RequestBody RegisterRequest request
    ) {
        turnstile.verify(request.getTurnstileToken());
        authService.register(request);
        return ResponseEntity.ok().build();
    }

    @PostMapping("/confirm-email")
    public ResponseEntity<Void> confirmEmail(
            @Valid @RequestBody ConfirmEmailRequest r
    ) {
        authService.confirmEmail(r.email, r.code);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/resend-otp")
    public ResponseEntity<Void> resendOtp(
            @Valid @RequestBody ResendOtpRequest r
    ) {
        authService.resendOtp(r.email);
        return ResponseEntity.noContent().build();
    }

    /** Login step 1: emails a 6-digit code to a registered customer (the human check is asked here, where mail can be abused). */
    @PostMapping("/email-code")
    public ResponseEntity<Void> emailCode(
            @Valid @RequestBody LoginCodeRequest r
    ) {
        turnstile.verify(r.getTurnstileToken());
        authService.requestLoginCode(r.getEmail());
        return ResponseEntity.noContent().build();
    }

    /** Login step 2: the email and the code that was emailed. */
    @PostMapping("/login")
    public ResponseEntity<LoginResponse> login(
            @Valid @RequestBody LoginRequest r
    ) {
        return ResponseEntity.ok(authService.login(r));
    }

    @PostMapping("/refresh")
    public ResponseEntity<LoginResponse> refresh(
            @Valid @RequestBody RefreshTokenRequest r
    ) {
        return ResponseEntity.ok(authService.refreshToken(r.refreshToken));
    }

    @PostMapping("/logout")
    public ResponseEntity<Void> logout(
            @RequestBody(required = false) RefreshTokenRequest r
    ) {
        if (r != null) {
            authService.logout(r.refreshToken);
        }
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/biometric/registration-challenge")
    public ResponseEntity<BiometricService.ChallengeResponse> biometricRegistrationChallenge(
            org.springframework.security.core.Authentication authentication) {
        return ResponseEntity.ok(
                biometricService.createRegistrationChallenge(
                        UUID.fromString(authentication.getName())
                )
        );
    }

    @PostMapping("/biometric/register")
    public ResponseEntity<BiometricService.RegistrationResponse> biometricRegister(
            @RequestBody BiometricService.RegistrationRequest request,
            org.springframework.security.core.Authentication authentication) {
        return ResponseEntity.ok(
                biometricService.register(
                        UUID.fromString(authentication.getName()),
                        request
                )
        );
    }

    @PostMapping("/biometric/challenge")
    public ResponseEntity<BiometricService.ChallengeResponse> biometricChallenge(
            @RequestBody BiometricService.LoginChallengeRequest request) {
        if (request.credentialId() == null || request.credentialId().isBlank()) {
            throw new IllegalArgumentException("credentialId is required");
        }
        return ResponseEntity.ok(
                biometricService.createLoginChallenge(request)
        );
    }

    @PostMapping("/biometric/login")
    public ResponseEntity<LoginResponse> biometricLogin(
            @RequestBody BiometricService.AuthenticateRequest request) {
        return ResponseEntity.ok(biometricService.authenticate(request));
    }

    @GetMapping("/biometric/credentials")
    public ResponseEntity<java.util.List<BiometricService.CredentialResponse>> biometricCredentials(
            org.springframework.security.core.Authentication authentication) {
        return ResponseEntity.ok(
                biometricService.list(UUID.fromString(authentication.getName()))
        );
    }

    @DeleteMapping("/biometric/credentials/{id}")
    public ResponseEntity<Void> revokeBiometricCredential(
            @PathVariable UUID id,
            org.springframework.security.core.Authentication authentication) {
        biometricService.revoke(
                UUID.fromString(authentication.getName()),
                id
        );
        return ResponseEntity.noContent().build();
    }

    /**
     * Starts the password-reset flow for a customer account. The response does not reveal
     * whether the email is registered.
     */
    @PostMapping("/forgot-password")
    public ResponseEntity<Void> forgotPassword(
            @Valid @RequestBody ForgotPasswordRequest r
    ) {
        turnstile.verify(r.getTurnstileToken());
        authService.requestPasswordReset(r.email);
        return ResponseEntity.noContent().build();
    }

    /**
     * Completes a password reset using the single-use reset token.
     */
    @PostMapping("/reset-password")
    public ResponseEntity<Void> resetPassword(
            @Valid @RequestBody ResetPasswordRequest r
    ) {
        authService.resetPassword(r.token, r.newPassword);
        return ResponseEntity.noContent().build();
    }

    /**
     * Starts the separate forgot-PIN recovery flow.
     * The response is identical for registered and unregistered emails.
     */
    @PostMapping("/forgot-pin")
    public ResponseEntity<Void> forgotPin(
            @Valid @RequestBody ForgotPinRequest r
    ) {
        turnstile.verify(r.getTurnstileToken());
        authService.requestPinReset(r.email);
        return ResponseEntity.noContent().build();
    }

    /**
     * Verifies the 6-digit PIN recovery code and returns a short-lived,
     * one-time recovery authorization. No login tokens are issued.
     */
    @PostMapping("/verify-pin-reset-code")
    public ResponseEntity<VerifyPinResetCodeResponse> verifyPinResetCode(
            @Valid @RequestBody VerifyPinResetCodeRequest r
    ) {
        String resetToken = authService.verifyPinResetCode(r.email, r.code);
        return ResponseEntity.ok(new VerifyPinResetCodeResponse(resetToken));
    }

    /**
     * Completes the forgot-PIN flow using the one-time recovery authorization.
     */
    @PostMapping("/reset-pin")
    public ResponseEntity<Void> resetPin(
            @Valid @RequestBody ResetPinRequest r
    ) {
        authService.resetPin(r.token, r.newPin);
        return ResponseEntity.noContent().build();
    }

    @Getter
    @Setter
    public static class ConfirmEmailRequest {
        @NotBlank
        @Email
        private String email;

        @NotBlank
        private String code;
    }

    @Getter
    @Setter
    public static class ResendOtpRequest {
        @NotBlank
        @Email
        private String email;
    }

    @Getter
    @Setter
    public static class RefreshTokenRequest {
        @NotBlank
        private String refreshToken;
    }

    @Getter
    @Setter
    public static class ForgotPasswordRequest {
        @NotBlank
        @Email
        private String email;

        /** Cloudflare "Verify you are human" result; only checked when Turnstile is switched on. */
        private String turnstileToken;
    }

    @Getter
    @Setter
    public static class ForgotPinRequest {
        @NotBlank
        @Email
        private String email;

        /** Cloudflare "Verify you are human" result; only checked when Turnstile is switched on. */
        private String turnstileToken;
    }

    @Getter
    @Setter
    public static class VerifyPinResetCodeRequest {
        @NotBlank
        @Email
        private String email;

        @NotBlank
        private String code;
    }

    @Getter
    @Setter
    public static class ResetPinRequest {
        @NotBlank
        private String token;

        @NotBlank
        private String newPin;
    }

    @Getter
    @AllArgsConstructor
    public static class VerifyPinResetCodeResponse {
        private String resetToken;
    }

    @Getter
    @Setter
    public static class ResetPasswordRequest {
        @NotBlank
        private String token;

        @NotBlank
        private String newPassword;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    public static class LoginResponse {
        private String accessToken;
        private String refreshToken;
        private String firstName;
        private String accountNumber;
        private String role;
    }
}