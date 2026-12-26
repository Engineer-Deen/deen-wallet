package com.glr.deenwallet.support;

import com.glr.deenwallet.user.User;
import com.glr.deenwallet.user.UserRepository;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Support tickets in Admin Messaging (/api/admin/tickets). Needs the Messaging section. */
@RestController
@RequestMapping("/api/admin/tickets")
public class SupportTicketAdminController {

    public record Reply(String message, List<SupportTicketService.FileIn> files) { }

    public record Status(String status) { }

    private final SupportTicketService service;
    private final UserRepository users;

    public SupportTicketAdminController(SupportTicketService service, UserRepository users) {
        this.service = service;
        this.users = users;
    }

    @GetMapping("/summary")
    public ResponseEntity<Map<String, Object>> summary() {
        admin();
        return ResponseEntity.ok(service.summary());
    }

    @GetMapping
    public ResponseEntity<Map<String, Object>> list(@RequestParam(name = "status", defaultValue = "OPEN") String status,
                                                    @RequestParam(name = "q", defaultValue = "") String q,
                                                    @RequestParam(name = "page", defaultValue = "0") int page) {
        admin();
        return ResponseEntity.ok(service.adminList(status, q, page));
    }

    @GetMapping("/files/{fileId}")
    public ResponseEntity<Map<String, Object>> file(@PathVariable("fileId") UUID fileId) {
        admin();
        return ResponseEntity.ok(service.fileForAdmin(fileId));
    }

    @GetMapping("/{id}")
    public ResponseEntity<Map<String, Object>> detail(@PathVariable("id") UUID id) {
        return ResponseEntity.ok(service.adminDetail(id, admin()));
    }

    @PostMapping("/{id}/reply")
    public ResponseEntity<Map<String, Object>> reply(@PathVariable("id") UUID id, @RequestBody Reply r) {
        return ResponseEntity.ok(service.adminReply(admin(), id, r.message(), r.files()));
    }

    @DeleteMapping("/{id}/messages/{mid}")
    public ResponseEntity<Map<String, Object>> deleteMessage(@PathVariable("id") UUID id, @PathVariable("mid") UUID mid, @RequestParam(value = "scope", defaultValue = "me") String scope) {
        return ResponseEntity.ok(service.adminDeleteMessage(admin(), id, mid, "all".equalsIgnoreCase(scope)));
    }

    /** status: CLOSED or OPEN (reopen). */
    @PostMapping("/{id}/status")
    public ResponseEntity<Map<String, Object>> status(@PathVariable("id") UUID id, @RequestBody Status r) {
        return ResponseEntity.ok(service.adminSetStatus(admin(), id, r.status()));
    }

    private User admin() {
        Authentication a = SecurityContextHolder.getContext().getAuthentication();
        if (a == null || !a.isAuthenticated()) throw new SecurityException("Not authenticated");
        User u = users.findById(UUID.fromString((String) a.getPrincipal())).orElseThrow(() -> new SecurityException("User not found"));
        if (!"SUPER_ADMIN".equals(u.getRole()) && !"ADMIN".equals(u.getRole())) throw new SecurityException("Access denied: admins only");
        if (!u.isActive()) throw new SecurityException("Admin account is inactive.");
        return u;
    }
}
