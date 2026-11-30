package com.glr.deenwallet.monitoring;

import com.glr.deenwallet.config.JwtService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Public endpoint (no login required) that receives client-side error reports from the
 * user app, so errors can be captured even on pages shown before login. If a valid JWT
 * is present in the Authorization header, the error is tagged with that user's ID;
 * otherwise it is stored anonymously. The app only calls this when an actual error or
 * rage-click happens.
 *
 * <p>Security: the endpoint accepts free-text fields from anyone on the internet, so it
 * is rate-limited per IP. Every stored field can later be shown in the admin dashboard,
 * so all of it is untrusted input.
 */
@RestController
@RequestMapping("/api/errors")
@RequiredArgsConstructor
public class ErrorLogController {

    private static final int MAX_MESSAGE_LENGTH = 2000;
    private static final int MAX_ACTION_BUFFER_LENGTH = 4000;
    private static final int MAX_REQUESTS_PER_WINDOW = 20;
    private static final Duration WINDOW = Duration.ofMinutes(10);

    private final ErrorLogRepository errorLogRepository;
    private final JwtService jwtService;
    private final Map<String, RateState> rateStates = new ConcurrentHashMap<>();

    // Security: enable only when the app runs behind a reverse proxy or load balancer
    // that overwrites (does not append to) X-Forwarded-For. Otherwise a client can send
    // a different fake value on every request and bypass the rate limit. When false,
    // the limiter uses the socket address, which cannot be spoofed.
    @org.springframework.beans.factory.annotation.Value("${app.errors.trust-forwarded-for:false}")
    private boolean trustForwardedFor;

    @PostMapping
    public ResponseEntity<Void> report(
            @Valid @RequestBody ErrorReportRequest request,
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestHeader(value = "User-Agent", required = false) String userAgent,
            HttpServletRequest httpRequest
    ) {
        if (isRateLimited(clientKey(httpRequest))) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).build();
        }

        ErrorLog errorLog = ErrorLog.builder()
                .userId(extractUserId(authHeader))
                .errorType(request.getErrorType())
                .message(truncate(request.getMessage(), MAX_MESSAGE_LENGTH))
                .statusCode(request.getStatusCode())
                .url(request.getUrl())
                // Always "user", whatever the request body claims. This endpoint is public,
                // so a client-supplied "admin" value must not be trusted: it would let anyone
                // inject fake admin-app errors into the admin dashboard. Only the
                // authenticated /api/admin/errors endpoint (AdminController) may record an
                // "admin" source.
                .sourceApp("user")
                .endpointPath(truncate(request.getEndpointPath(), 300))
                .httpMethod(truncate(request.getHttpMethod(), 10))
                .userAgent(userAgent)
                .actionBuffer(truncate(joinBuffer(request.getActionBuffer()), MAX_ACTION_BUFFER_LENGTH))
                .stack(truncate(request.getStack(), 10000))
                .line(request.getLine())
                .col(request.getCol())
                .build();

        errorLogRepository.save(errorLog);
        return ResponseEntity.noContent().build();
    }

    // Returns the user ID from a valid Bearer token, or null (anonymous) if the header
    // is missing, the token is invalid, or the subject is not a UUID.
    private UUID extractUserId(String authHeader) {
        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            return null;
        }
        String token = authHeader.substring(7);
        if (!jwtService.isValid(token)) {
            return null;
        }
        try {
            return UUID.fromString(jwtService.extractUserId(token));
        } catch (Exception e) {
            return null;
        }
    }

    private String joinBuffer(List<String> actionBuffer) {
        if (actionBuffer == null || actionBuffer.isEmpty()) {
            return null;
        }
        return String.join(" | ", actionBuffer);
    }

    private String truncate(String value, int maxLength) {
        if (value == null || value.length() <= maxLength) {
            return value;
        }
        return value.substring(0, maxLength);
    }

    private String clientKey(HttpServletRequest request) {
        if (trustForwardedFor) {
            String forwardedFor = request.getHeader("X-Forwarded-For");
            if (forwardedFor != null && !forwardedFor.isBlank()) {
                return forwardedFor.split(",")[0].trim();
            }
        }
        return request.getRemoteAddr();
    }

    // Fixed window per client key: at most MAX_REQUESTS_PER_WINDOW reports per WINDOW.
    // The map is in memory only and is reset on restart.
    private boolean isRateLimited(String key) {
        Instant now = Instant.now();
        if (rateStates.size() > 5000) {
            // Forget clients whose window has ended, so the map cannot keep growing.
            rateStates.values().removeIf(s -> {
                synchronized (s) {
                    return s.windowStart != null && Duration.between(s.windowStart, now).compareTo(WINDOW) > 0;
                }
            });
        }
        RateState state = rateStates.computeIfAbsent(key, k -> new RateState());
        synchronized (state) {
            if (state.windowStart == null || Duration.between(state.windowStart, now).compareTo(WINDOW) > 0) {
                state.windowStart = now;
                state.count = 0;
            }
            state.count++;
            return state.count > MAX_REQUESTS_PER_WINDOW;
        }
    }

    private static final class RateState {
        Instant windowStart;
        int count;
    }
}

