package com.glr.deenwallet.settings;

import com.glr.deenwallet.audit.AuditService;
import com.glr.deenwallet.user.User;
import com.glr.deenwallet.user.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Fees &amp; Limits menu of the Admin app. Reading and saving are for super admins only, and saving needs the super admin's PIN.
 * Every change is written to the audit log with the old and the new value.
 */
@RestController
@RequestMapping("/api/admin/platform-settings")
@RequiredArgsConstructor
public class PlatformSettingsController {

    public record SaveRequest(String section, Map<String, String> values, String pin) { }

    private final PlatformSettings settings;
    private final UserRepository users;
    private final PasswordEncoder passwordEncoder;
    private final AuditService audit;

    @GetMapping
    public ResponseEntity<Map<String, Object>> view() {
        superAdmin();
        return ResponseEntity.ok(body());
    }

    @PutMapping
    public ResponseEntity<Map<String, Object>> save(@RequestBody SaveRequest r) {
        User me = superAdmin();
        if (r == null || r.section() == null) throw new IllegalArgumentException("Choose a section.");
        verifyPin(me, r.pin());
        List<String> changes = settings.save(r.section(), r.values());
        if (!changes.isEmpty()) {
            audit.record(me, "FEES", "FEES_CHANGED", "Changed fees or limits: " + String.join("; ", changes), null, null, null, null);
        }
        Map<String, Object> out = body();
        out.put("changed", changes.size());
        return ResponseEntity.ok(out);
    }

    private Map<String, Object> body() {
        List<Map<String, Object>> sections = new ArrayList<>();
        for (PlatformSettings.Section s : PlatformSettings.sections()) {
            List<Map<String, Object>> items = new ArrayList<>();
            for (PlatformSettings.Def x : s.items()) {
                Map<String, Object> i = new LinkedHashMap<>();
                i.put("key", x.key());
                i.put("label", x.label());
                i.put("help", x.help());
                i.put("unit", x.unit());
                i.put("value", PlatformSettings.get(x.key()).stripTrailingZeros().toPlainString());
                i.put("default", x.def().stripTrailingZeros().toPlainString());
                i.put("min", x.min().stripTrailingZeros().toPlainString());
                i.put("max", x.max().stripTrailingZeros().toPlainString());
                items.add(i);
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", s.id());
            m.put("title", s.title());
            m.put("about", s.about());
            m.put("items", items);
            sections.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sections", sections);
        out.put("at", Instant.now().toString());
        return out;
    }

    /** Checks the admin's 4-digit PIN. A wrong PIN is counted, and from the second failed attempt the PIN is disabled until the admin logs in again. */
    private void verifyPin(User me, String pin) {
        if (pin == null || !pin.matches("^\\d{4}$")) throw new IllegalArgumentException("Enter your 4-digit PIN.");
        User fresh = users.findById(me.getId()).orElseThrow(() -> new IllegalArgumentException("Admin account not found."));
        if (fresh.getPinHash() == null || fresh.getPinHash().isEmpty()) {
            throw new IllegalArgumentException("Set your admin PIN first (Menu > Security).");
        }
        if (passwordEncoder.matches(pin, fresh.getPinHash())) {
            users.clearFailedPinAttempts(me.getId());
            return;
        }
        com.glr.deenwallet.monitoring.SecurityTag.tag("PIN_FAILED");
        users.recordFailedPinAttempt(me.getId(), Instant.now());
        User state = users.findById(me.getId()).orElse(fresh);
        if (state.getPinAttempts() >= 2) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "PIN is disabled. Please log in again.");
        }
        throw new IllegalArgumentException("Wrong PIN. Please try again.");
    }

    private User superAdmin() {
        Authentication a = SecurityContextHolder.getContext().getAuthentication();
        if (a == null || !a.isAuthenticated()) throw new SecurityException("Not authenticated");
        User u = users.findById(UUID.fromString((String) a.getPrincipal())).orElseThrow(() -> new SecurityException("User not found"));
        if (!"SUPER_ADMIN".equals(u.getRole())) throw new SecurityException("Access denied: super admin only");
        if (!u.isActive()) throw new SecurityException("Admin account is inactive.");
        return u;
    }
}
