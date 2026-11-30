package com.glr.deenwallet.auth;
import lombok.*;
/** Login result returned to the app: access and refresh tokens plus basic account details. */
@Getter @Setter @NoArgsConstructor @AllArgsConstructor
public class LoginResponse { private String accessToken; private String refreshToken; private String firstName; private String accountNumber; private String role; }

