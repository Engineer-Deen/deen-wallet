package com.glr.deenwallet.config;

import com.glr.deenwallet.user.User;
import com.glr.deenwallet.user.UserRepository;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.lang.NonNull;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;
import java.util.UUID;

/**
 * Authenticates each request that carries a Bearer access token. It rejects tokens of removed devices
 * and re-checks the account in the database on every request before setting the security context.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class JwtAuthFilter extends OncePerRequestFilter {

    private final JwtService jwtService;
    private final UserRepository userRepository;
    private final com.glr.deenwallet.auth.DeviceSessionService deviceSessions;

    /** What the filter needs to know about an account, remembered for a few seconds so a burst of requests reads the database once. */
    private record Snap(String role, boolean active, boolean locked, int pinAttempts, boolean recoveryRequired, long at) { }
    private static final long STATUS_TTL_MS = 3_000L;
    private final java.util.concurrent.ConcurrentHashMap<UUID, Snap> statusCache = new java.util.concurrent.ConcurrentHashMap<>();

    /** Forgets what is remembered about this account, so its next request reads the database. */
    public void forget(UUID userId) {
        if (userId != null) statusCache.remove(userId);
    }

    /** Only healthy accounts are remembered, so a blocked account that is then unblocked is never held back by an old answer. */
    private Snap status(UUID id) {
        long now = System.currentTimeMillis();
        Snap s = statusCache.get(id);
        if (s != null && now - s.at() < STATUS_TTL_MS) return s;
        User u = userRepository.findById(id).orElse(null);
        if (u == null) { statusCache.remove(id); return null; }
        s = new Snap(u.getRole(), u.isActive(), u.isLocked(), u.getPinAttempts(), u.isAdminRecoveryRequired(), now);
        boolean healthy = s.active() && !s.locked() && s.pinAttempts() < 2 && !s.recoveryRequired();
        if (healthy) {
            if (statusCache.size() > 20_000) statusCache.clear();
            statusCache.put(id, s);
        } else {
            statusCache.remove(id);
        }
        return s;
    }

    /** The Partner API (/v1) is authenticated by API key (ApiKeyFilter), so a key must never be read as a login token here. */
    @Override
    protected boolean shouldNotFilter(@NonNull HttpServletRequest req) {
        String p = req.getRequestURI();
        return p.equals("/v1") || p.startsWith("/v1/");
    }

    @Override
    protected void doFilterInternal(
            @NonNull HttpServletRequest req,
            @NonNull HttpServletResponse res,
            @NonNull FilterChain chain
    ) throws ServletException, IOException {

        String header = req.getHeader("Authorization");

        if (header != null && header.startsWith("Bearer ")) {
            String token = header.substring(7);

            // 1. Check that this is a valid, unexpired access token.
            if (!jwtService.isAccessToken(token)) {
                sendErrorResponse(res, HttpServletResponse.SC_UNAUTHORIZED,
                        "Access token expired or invalid. Please refresh your session.");
                return;
            }

            try {
                String uid = jwtService.extractUserId(token);
                String role = jwtService.extractRole(token);

                // A device removed under "Trusted Devices" stops working right away,
                // without waiting for its short-lived access token to expire.
                String sid = jwtService.extractSessionId(token);
                if (sid != null && deviceSessions.isEnded(sid)) {
                    SecurityContextHolder.clearContext();
                    sendErrorResponse(res, HttpServletResponse.SC_UNAUTHORIZED,
                            "This device was signed out of the account. Please log in again.");
                    return;
                }

                if (role != null && !role.isBlank()) {
                    // 2. Check the account in the database for every role, so a locked or deactivated
                    //    account (for example after suspected fraud) is blocked immediately.
                    //    Admins are also blocked after 2 or more failed PIN attempts, and a super
                    //    admin is blocked while admin recovery is required.
                    boolean privileged = "ADMIN".equals(role) || "SUPER_ADMIN".equals(role);
                    Snap current = status(UUID.fromString(uid));

                    boolean invalid = current == null
                            || !role.equals(current.role())
                            || !current.active()
                            || current.locked();
                    if (!invalid && privileged) {
                        invalid = current.pinAttempts() >= 2
                                || ("SUPER_ADMIN".equals(role) && current.recoveryRequired());
                    }
                    if (invalid) {
                        SecurityContextHolder.clearContext();
                        sendErrorResponse(res, HttpServletResponse.SC_FORBIDDEN, privileged
                                ? "Admin session is no longer authorized. Please log in or complete recovery again."
                                : "Your account is not currently active. Please contact support.");
                        return;
                    }

                    // An agent token works only on the agent endpoints, never on customer or admin ones.
                    if ("AGENT".equals(role) && !req.getRequestURI().startsWith("/api/agent/")) {
                        SecurityContextHolder.clearContext();
                        sendErrorResponse(res, HttpServletResponse.SC_FORBIDDEN, "This account cannot use this service.");
                        return;
                    }

                    // 3. Mark the request as authenticated with the role from the token.
                    UsernamePasswordAuthenticationToken authToken = new UsernamePasswordAuthenticationToken(
                            uid,
                            null,
                            List.of(new SimpleGrantedAuthority("ROLE_" + role))
                    );
                    SecurityContextHolder.getContext().setAuthentication(authToken);
                    com.glr.deenwallet.monitoring.SecurityTag.good(req);
                }
            } catch (IllegalArgumentException e) {
                SecurityContextHolder.clearContext();
                sendErrorResponse(res, HttpServletResponse.SC_UNAUTHORIZED, "Invalid session token format.");
                return;
            } catch (Exception e) {
                log.error("Unexpected error validating session in JwtAuthFilter", e);
                SecurityContextHolder.clearContext();
                sendErrorResponse(res, HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
                        "Something went wrong verifying your session. Please try again.");
                return;
            }
        }

        chain.doFilter(req, res);
    }

    /** Writes a JSON body {"message": ...}. Messages must be plain text without quotes. */
    private void sendErrorResponse(HttpServletResponse response, int status, String message) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");
        response.getWriter().write(String.format("{\"message\":\"%s\"}", message));
    }
}