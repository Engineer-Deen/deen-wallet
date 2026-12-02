package com.glr.deenwallet.auth;

import jakarta.validation.constraints.NotBlank;
import lombok.Getter;
import lombok.Setter;

/** Body of the login call: the email and the 6-digit code that was emailed to it. There is no password. */
@Getter
@Setter
public class LoginRequest {

    @NotBlank(message = "Email is required")
    private String email;

    @NotBlank(message = "Enter the 6-digit code from your email")
    @jakarta.validation.constraints.Size(max = 12, message = "Enter the 6-digit code from your email")
    private String code;
}
