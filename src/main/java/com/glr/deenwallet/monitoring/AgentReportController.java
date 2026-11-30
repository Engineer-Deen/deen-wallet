package com.glr.deenwallet.monitoring;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Receives the once-a-minute report from an extra machine. Open to the internet, so the secret token is checked first. */
@RestController
@RequestMapping("/api/monitor/agent")
public class AgentReportController {

    private static final int MAX_BYTES = 200_000;

    // After 5 wrong tokens in 10 minutes an address is refused for the rest of that window, so the token cannot be guessed.
    private static final int MAX_BAD_TOKENS = 5;
    private static final long BAD_TOKEN_WINDOW_MS = 10 * 60 * 1000L;
    private final Map<String, Deque<Long>> badTokens = new ConcurrentHashMap<>();

    private final AgentReportService service;
    private final SecurityEventService events;
    // Created here because the app has no ObjectMapper bean to inject.
    private final ObjectMapper mapper = new ObjectMapper();

    public AgentReportController(AgentReportService service, SecurityEventService events) {
        this.service = service;
        this.events = events;
    }

    /**
     * Order of checks: feature enabled, token, body size (max 200,000 bytes), JSON format, then content.
     * A wrong token is recorded as a security event.
     */
    @PostMapping("/report")
    public ResponseEntity<Void> report(@RequestHeader(value = "X-Agent-Token", required = false) String token, HttpServletRequest http) throws IOException {
        if (!service.enabled()) return ResponseEntity.notFound().build();
        if (tooManyBadTokens(http.getRemoteAddr())) return ResponseEntity.status(429).build();
        if (!service.tokenOk(token)) {
            noteBadToken(http.getRemoteAddr());
            events.record(http.getRemoteAddr(), "ADMIN_PROBE", "POST", "/api/monitor/agent/report", 401, http.getHeader("User-Agent"), "Wrong monitoring token");
            return ResponseEntity.status(401).build();
        }
        byte[] raw = http.getInputStream().readNBytes(MAX_BYTES + 1);
        if (raw.length > MAX_BYTES) return ResponseEntity.status(413).build();
        Map<String, Object> body;
        try {
            body = mapper.readValue(raw, new TypeReference<Map<String, Object>>() { });
        } catch (IOException e) {
            return ResponseEntity.badRequest().build();
        }
        String refused = service.accept(http.getRemoteAddr(), body);
        if (refused != null) return ResponseEntity.badRequest().build();
        return ResponseEntity.noContent().build();
    }

    /** True while this address has used up its wrong-token allowance. */
    private boolean tooManyBadTokens(String ip) {
        Deque<Long> times = badTokens.get(ip);
        if (times == null) return false;
        synchronized (times) {
            long cutoff = System.currentTimeMillis() - BAD_TOKEN_WINDOW_MS;
            while (!times.isEmpty() && times.peekFirst() < cutoff) times.pollFirst();
            return times.size() >= MAX_BAD_TOKENS;
        }
    }

    /** Remembers one wrong token from this address, and forgets old addresses so the map cannot grow without limit. */
    private void noteBadToken(String ip) {
        long now = System.currentTimeMillis();
        if (badTokens.size() > 5000) {
            badTokens.values().removeIf(t -> {
                synchronized (t) { return t.isEmpty() || t.peekLast() < now - BAD_TOKEN_WINDOW_MS; }
            });
        }
        Deque<Long> times = badTokens.computeIfAbsent(ip, k -> new ArrayDeque<>());
        synchronized (times) { times.addLast(now); }
    }
}
