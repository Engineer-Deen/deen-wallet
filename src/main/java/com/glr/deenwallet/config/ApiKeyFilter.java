package com.glr.deenwallet.config;

import com.glr.deenwallet.agent.BusinessApiKeyService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Authenticates Partner API requests (/v1/**) by API key, sent as "Authorization: Bearer dw_live_..." or in "X-Api-Key". It runs only inside
 * the Spring Security chain (see SecurityFilterRegistrationConfig). A key that is missing, unknown or revoked gets 401; a key that sends too
 * many requests gets 429.
 */
@Component
public class ApiKeyFilter extends OncePerRequestFilter {

    public static final String ATTR = "dw.partner.auth";

    private final BusinessApiKeyService keys;

    public ApiKeyFilter(BusinessApiKeyService keys) {
        this.keys = keys;
    }

    @Override
    protected boolean shouldNotFilter(@NonNull HttpServletRequest req) {
        String p = req.getRequestURI();
        return !(p.equals("/v1") || p.startsWith("/v1/"));
    }

    @Override
    protected void doFilterInternal(@NonNull HttpServletRequest req, @NonNull HttpServletResponse res, @NonNull FilterChain chain)
            throws ServletException, IOException {
        String key = req.getHeader("X-Api-Key");
        if (key == null || key.isBlank()) {
            String h = req.getHeader("Authorization");
            if (h != null && h.regionMatches(true, 0, "Bearer ", 0, 7)) key = h.substring(7);
        }
        if (key == null || key.isBlank()) {
            fail(res, 401, "missing_api_key", "Send your API key as Authorization: Bearer <key>.");
            return;
        }
        String account = req.getHeader("DeenWallet-Account-Id");
        if (account == null || account.isBlank()) {
            fail(res, 401, "missing_account_id", "Send your Account ID in the DeenWallet-Account-Id header.");
            return;
        }
        BusinessApiKeyService.Auth auth = keys.authenticate(key, account);
        if (auth == null) {
            fail(res, 401, "invalid_api_key", "The API key or the Account ID is not valid, or the key was revoked.");
            return;
        }
        if (!keys.allow(auth.keyId())) {
            res.setHeader("Retry-After", "10");
            fail(res, 429, "rate_limited", "Too many requests. Please slow down and try again in a few seconds.");
            return;
        }
        req.setAttribute(ATTR, auth);
        chain.doFilter(req, res);
    }

    private static void fail(HttpServletResponse res, int status, String code, String message) throws IOException {
        res.setStatus(status);
        res.setContentType("application/json");
        res.setCharacterEncoding("UTF-8");
        res.getWriter().write("{\"error\":{\"code\":\"" + code + "\",\"message\":\"" + message + "\"}}");
    }
}
