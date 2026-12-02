package com.glr.deenwallet.auth;

import jakarta.validation.constraints.NotBlank;
import lombok.Getter;
import lombok.Setter;

/** Body of the "email me a login code" call. */
@Getter
@Setter
public class LoginCodeRequest {

    @NotBlank(message = "Email is required")
    private String email;

    /** Cloudflare "Verify you are human" result; only checked when Turnstile is switched on. */
    private String turnstileToken;
}
