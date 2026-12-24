package com.glr.deenwallet.agent;

import com.glr.deenwallet.admin.AdminSections;
import com.glr.deenwallet.user.User;
import com.glr.deenwallet.user.UserRepository;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** Admin view of the transfers agents send abroad (/api/admin/agent-abroad). Same access as the admin Send Abroad section. */
@RestController
@RequestMapping("/api/admin/agent-abroad")
public class AgentAbroadAdminController {

    private final AgentAbroadService service;
    private final UserRepository users;

    public AgentAbroadAdminController(AgentAbroadService service, UserRepository users) {
        this.service = service;
        this.users = users;
    }

    @GetMapping("/transfers")
    public ResponseEntity<?> list(@RequestParam(defaultValue = "") String q) {
        admin();
        return ResponseEntity.ok(service.adminList(q));
    }

    @PostMapping("/transfers/{id}/check")
    public ResponseEntity<?> check(@PathVariable UUID id) {
        admin();
        return ResponseEntity.ok(service.adminCheck(id));
    }

    private User admin() {
        Authentication a = SecurityContextHolder.getContext().getAuthentication();
        if (a == null || !a.isAuthenticated()) throw new SecurityException("Not authenticated");
        User u = users.findById(UUID.fromString((String) a.getPrincipal())).orElseThrow(() -> new SecurityException("User not found"));
        boolean staff = "SUPER_ADMIN".equals(u.getRole()) || "ADMIN".equals(u.getRole());
        if (!staff || !u.isActive()) throw new SecurityException("Agent transfers are only available to admins.");
        if ("ADMIN".equals(u.getRole()) && AdminSections.parse(u.getDeniedSections()).contains("send-abroad")) {
            throw new SecurityException("You do not have access to Send Abroad. Ask the super admin to give you access.");
        }
        return u;
    }
}
