package com.glr.deenwallet.support;

import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** The customer's side of support tickets (/api/tickets): write to DeenWallet Transfer and read the replies. */
@RestController
@RequestMapping("/api/tickets")
public class SupportTicketController {

    public record NewTicket(String subject, String category, String reference, String message, List<SupportTicketService.FileIn> files) { }

    public record Message(String message, List<SupportTicketService.FileIn> files) { }

    private final SupportTicketService service;

    public SupportTicketController(SupportTicketService service) {
        this.service = service;
    }

    @GetMapping
    public ResponseEntity<Map<String, Object>> list() {
        return ResponseEntity.ok(service.listForUser(me()));
    }

    @PostMapping
    public ResponseEntity<Map<String, Object>> create(@RequestBody NewTicket r) {
        return ResponseEntity.ok(service.create(me(), r.subject(), r.category(), r.reference(), r.message(), r.files()));
    }

    @GetMapping("/unread")
    public ResponseEntity<Map<String, Object>> unread() {
        return ResponseEntity.ok(service.unreadForUser(me()));
    }

    @GetMapping("/files/{fileId}")
    public ResponseEntity<Map<String, Object>> file(@PathVariable("fileId") UUID fileId) {
        return ResponseEntity.ok(service.fileForUser(me(), fileId));
    }

    @GetMapping("/{id}/avatars")
    public ResponseEntity<Map<String, Object>> avatars(@PathVariable("id") UUID id) {
        return ResponseEntity.ok(service.avatarsForUser(me(), id));
    }

    @GetMapping("/{id}")
    public ResponseEntity<Map<String, Object>> detail(@PathVariable("id") UUID id) {
        return ResponseEntity.ok(service.detailForUser(me(), id));
    }

    @PostMapping("/{id}/messages")
    public ResponseEntity<Map<String, Object>> reply(@PathVariable("id") UUID id, @RequestBody Message r) {
        return ResponseEntity.ok(service.userReply(me(), id, r.message(), r.files()));
    }

    /** scope: "me" hides the message for the customer only; "all" shows "This message was deleted" to both sides. */
    @DeleteMapping("/{id}/messages/{mid}")
    public ResponseEntity<Map<String, Object>> deleteMessage(@PathVariable("id") UUID id, @PathVariable("mid") UUID mid, @RequestParam(value = "scope", defaultValue = "me") String scope) {
        return ResponseEntity.ok(service.userDeleteMessage(me(), id, mid, "all".equalsIgnoreCase(scope)));
    }

    @PostMapping("/{id}/close")
    public ResponseEntity<Map<String, Object>> close(@PathVariable("id") UUID id) {
        return ResponseEntity.ok(service.userClose(me(), id));
    }

    private UUID me() {
        return UUID.fromString((String) SecurityContextHolder.getContext().getAuthentication().getPrincipal());
    }
}
