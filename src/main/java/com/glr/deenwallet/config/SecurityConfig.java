package com.glr.deenwallet.config;

import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.util.Arrays;
import java.util.List;

/**
 * Spring Security setup: stateless JWT authentication, CORS, role rules per URL prefix and response security headers.
 * Customers have role USER; admins have ADMIN or SUPER_ADMIN.
 */
@Configuration
@EnableWebSecurity
@RequiredArgsConstructor
public class SecurityConfig {

    private final JwtAuthFilter jwtAuthFilter;
    private final RateLimitFilter rateLimitFilter;
    private final ApiKeyFilter apiKeyFilter;

    @Value("${app.cors.allowed-origins:http://localhost:8081,http://127.0.0.1:8081,https://deenwallapp.com,https://api.deenwallapp.com}")
    private String origins;

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public CorsConfigurationSource corsConfigurationSource() {
        CorsConfiguration config = new CorsConfiguration();

        // Split by comma, trim whitespace, and strip trailing slashes
        // for clean Origin header matching.
        List<String> allowedList = Arrays.stream(origins.split(","))
                .map(String::trim)
                .filter(x -> !x.isBlank())
                .map(url -> url.endsWith("/") ? url.substring(0, url.length() - 1) : url)
                .toList();

        config.setAllowedOriginPatterns(allowedList);
        config.setAllowedMethods(List.of("GET", "POST", "PUT", "DELETE", "OPTIONS"));
        config.setAllowedHeaders(List.of("*"));
        config.setExposedHeaders(List.of("X-Reason", "X-Recovery-Required", "Retry-After"));
        config.setAllowCredentials(true);

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", config);

        return source;
    }

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http) throws Exception {
        http
                .cors(cors -> cors.configurationSource(corsConfigurationSource()))
                // CSRF is not needed: requests carry a bearer token, not a cookie session.
                .csrf(csrf -> csrf.disable())
                .sessionManagement(session ->
                        session.sessionCreationPolicy(SessionCreationPolicy.STATELESS)
                )
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()

                        // Must stay before the public /api/auth/** rule below: the first matching rule wins.
                        .requestMatchers(
                                "/api/auth/biometric/registration-challenge",
                                "/api/auth/biometric/register",
                                "/api/auth/biometric/credentials/**"
                        ).hasRole("USER")

                        // Public pages, assets, webhooks and sign-in endpoints. Providers and apps call these without a JWT.
                        .requestMatchers(
                                "/",
                                "/welcome.html",
                                "/privacy.html",
                                "/terms.html",
                                "/index.html",
                                "/auth.html",
                                "/reset-pin.html",
                                "/admin-reset-password.html",
                                "/admin-reset-pin.html",
                                "/admin.html",
                                "/agent.html",
                                "/api/agent/auth/**",
                                "/transactions.html",
                                "/pay.html",
                                "/bank-return.html",
                                "/wallet-return.html",
                                "/p/**",
                                "/r/**",
                                "/receive",
                                "/api/public/receive/**",
                                "/abroad.html",
                                "/api/public/abroad/**",
                                "/qr.js",
                                "/voice-composer.js",
                                "/save-file.js",
                                "/human-check.js",
                                "/api/public/pay/**",
                                "/api/ussd/**",
                                "/config.js",
                                "/deenwallet-client.js",
                                "/firebase-messaging-sw.js",
                                "/deenwallet-logo.png",
                                "/deenwallet-logo-sm.png",
                                "/deenwallet-logo-md.png",
                                "/favicon.ico",
                                "/error",
                                "/assets/**",
                                "/downloads/**",
                                "/api/auth/**",
                                "/api/admin/auth/**",
                                "/api/v1/webhooks/monime",
                                "/api/v1/webhooks/honeycoin",
                                "/api/v1/webhooks/honeycoin-wallet/**",
                                "/api/v1/webhooks/pawapay/**",
                                "/api/v1/webhooks/leogc",
                                "/api/errors",
                                "/api/app/version",
                                "/api/app/android-update",
                                "/api/app/support-whatsapp",
                                "/api/app/admin-android-update",
                                "/api/app/admin-android-update/authorize",
                                "/api/app/admin-android-update/download",
                                "/api/providers/prefixes",
                                "/api/config/firebase-web",
                                "/api/auth/biometric/challenge",
                                "/api/auth/biometric/login",
                                "/icon-192.png",
                                "/flags/**",
                                "/dw-agent.py",
                                "/.well-known/assetlinks.json",
                                "/api/monitor/agent/report",
                                "/mcp",    // public documentation MCP server (read-only)
                                "/v1/**"   // the Partner API: checked by ApiKeyFilter
                        ).permitAll()

                        // User-protected endpoints
                        .requestMatchers(
                                "/api/users/**",
                                "/api/transactions/**",
                                "/api/recipients/**",
                                "/api/payment-requests/**",
                                "/api/crypto/**",
                                "/api/accounts/**",
                                "/api/bank-transfers/**",
                                "/api/cross-border/**",
                                "/api/my-wallet/**",
                                "/api/abroad/**",
                                "/api/tickets/**",
                                "/api/cards/**",
                                "/api/notifications/**"
                        ).hasRole("USER")

                        // Agent-protected endpoints (DeenWallet Agents)
                        .requestMatchers("/api/agent/**").hasRole("AGENT")

                        // Admin-protected endpoints
                        .requestMatchers(
                                "/api/admin/**",
                                "/api/support/**"
                        ).hasAnyRole("ADMIN", "SUPER_ADMIN")

                        .anyRequest().authenticated()
                )
                .addFilterBefore(
                        jwtAuthFilter,
                        UsernamePasswordAuthenticationFilter.class
                )
                .addFilterAfter(rateLimitFilter, JwtAuthFilter.class)
                .addFilterAfter(apiKeyFilter, JwtAuthFilter.class)
                // The content security policy is report-only: violations are reported, not blocked.
                .headers(h -> h
                        .contentSecurityPolicy(csp -> csp.reportOnly().policyDirectives(
                                "default-src 'self'; script-src 'self' 'unsafe-inline' https://www.gstatic.com https://cdnjs.cloudflare.com; "
                                        + "style-src 'self' 'unsafe-inline' https://fonts.googleapis.com; font-src 'self' https://fonts.gstatic.com data:; "
                                        + "img-src 'self' data: https:; connect-src 'self' https://api.deenwallapp.com https://*.googleapis.com https://*.firebaseio.com; "
                                        + "frame-src 'self' https:; frame-ancestors 'self'; base-uri 'self'; form-action 'self'"))
                        .frameOptions(fo -> fo.sameOrigin())
                        // The part of the policy that cannot break a page is enforced; the script and style rules above stay report-only.
                        .addHeaderWriter(new org.springframework.security.web.header.writers.StaticHeadersWriter(
                                "Content-Security-Policy", "object-src 'none'; base-uri 'self'; frame-ancestors 'self'"))
                        .httpStrictTransportSecurity(hsts -> hsts.includeSubDomains(true).maxAgeInSeconds(31536000))
                        .referrerPolicy(rp -> rp.policy(org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter.ReferrerPolicy.STRICT_ORIGIN_WHEN_CROSS_ORIGIN)));

        return http.build();
    }
}