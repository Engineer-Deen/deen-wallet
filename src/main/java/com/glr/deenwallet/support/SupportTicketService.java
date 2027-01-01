package com.glr.deenwallet.support;

import com.glr.deenwallet.audit.AuditService;
import com.glr.deenwallet.notification.AdminAlertService;
import com.glr.deenwallet.notification.NotificationService;
import com.glr.deenwallet.notification.PushNotificationService;
import com.glr.deenwallet.photo.UserPhotoService;
import com.glr.deenwallet.user.User;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.util.Base64;
import java.util.HashMap;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Support tickets. A customer opens a ticket from the Support screen of the user app and writes to DeenWallet Transfer; admins read and answer it
 * from Admin Messaging. Each ticket is a thread of messages with a status: OPEN (waiting for an admin), ANSWERED (an admin replied) or CLOSED.
 */
@Service
public class SupportTicketService {

    private static final Logger log = LoggerFactory.getLogger(SupportTicketService.class);

    static final Set<String> CATEGORIES = Set.of("GENERAL", "TRANSACTION", "ACCOUNT", "KYC", "WALLET", "OTHER");
    private static final int MAX_OPEN_PER_USER = 3;
    private static final int MAX_NEW_PER_DAY = 10;
    private static final int MAX_MESSAGES_PER_HOUR = 20;
    private static final int PAGE = 20;
    private static final int MAX_FILES = 3;
    private static final int MAX_FILE_BYTES = 900_000;
    private static final int MAX_AUDIO_BYTES = 1_200_000;
    private static final int MAX_AUDIO_MS = 185_000;

    /** One photo or voice note sent by an app: its name and the file as base64 (a data: address is accepted too); a voice note also says how long it is. */
    public record FileIn(String name, String data, Integer durationMs, String waveform) { }

    private record Stored(String name, String type, byte[] bytes, Integer durationMs, String waveform) { }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final NotificationService notifications;
    private final PushNotificationService push;
    private final AdminAlertService adminAlerts;
    private final AuditService audit;
    private final UserPhotoService photos;

    public SupportTicketService(JdbcTemplate jdbc, TransactionTemplate tx, NotificationService notifications, PushNotificationService push,
                                AdminAlertService adminAlerts, AuditService audit, UserPhotoService photos) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.notifications = notifications;
        this.push = push;
        this.adminAlerts = adminAlerts;
        this.audit = audit;
        this.photos = photos;
    }

    // ------------------------------------------------------------------ customer

    public Map<String, Object> create(UUID userId, String subject, String category, String reference, String message, List<FileIn> files) {
        String subj = clean(subject, 120);
        String body = clean(message, 2000);
        if (subj.length() < 3) throw new IllegalArgumentException("Please write a short subject (at least 3 letters).");

        String cat = category == null ? "GENERAL" : category.trim().toUpperCase();
        if (!CATEGORIES.contains(cat)) cat = "GENERAL";
        String ref = clean(reference, 60);
        final List<Stored> pics = decodeFiles(files);
        if (body.length() < 3 && pics.isEmpty()) throw new IllegalArgumentException("Please describe the problem: write a message, add a photo or record a voice note.");
        Integer open = jdbc.queryForObject("SELECT COUNT(*) FROM support_tickets WHERE user_id = ? AND status <> 'CLOSED'", Integer.class, userId);
        if (open != null && open >= MAX_OPEN_PER_USER) {
            throw new IllegalArgumentException("You already have " + MAX_OPEN_PER_USER + " open tickets. Please wait for a reply or close one first.");
        }
        Integer today = jdbc.queryForObject("SELECT COUNT(*) FROM support_tickets WHERE user_id = ? AND created_at > now() - interval '24 hours'", Integer.class, userId);
        if (today != null && today >= MAX_NEW_PER_DAY) throw new IllegalArgumentException("You have sent many tickets today. Please try again tomorrow.");
        final UUID id = UUID.randomUUID();
        final String c = cat;
        final String code = tx.execute(s -> {
            Long n = jdbc.queryForObject("SELECT nextval('support_ticket_seq')", Long.class);
            String tc = "TK-" + n;
            jdbc.update("INSERT INTO support_tickets (id, code, user_id, subject, category, reference) VALUES (?, ?, ?, ?, ?, ?)",
                    id, tc, userId, subj, c, ref.isEmpty() ? null : ref);
            addMessage(id, "USER", userId, body, pics);
            return tc;
        });
        alertAdmins("New support ticket " + code, subj);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("code", code);
        return out;
    }

    public Map<String, Object> listForUser(UUID userId) {
        List<Map<String, Object>> rows = jdbc.query(
                "SELECT t.id, t.code, t.subject, t.category, t.status, t.user_unread, t.updated_at, "
                        + "(SELECT COALESCE(NULLIF(CASE WHEN m.deleted_at IS NOT NULL THEN '[deleted]' ELSE m.body END, ''), (SELECT CASE WHEN f.content_type LIKE 'audio/%' THEN '[voice]' ELSE '[photo]' END FROM support_ticket_files f WHERE f.message_id = m.id ORDER BY f.created_at LIMIT 1), '') "
                        + "FROM support_ticket_messages m WHERE m.ticket_id = t.id ORDER BY m.created_at DESC LIMIT 1) AS last_body "
                        + "FROM support_tickets t WHERE t.user_id = ? ORDER BY t.updated_at DESC LIMIT 50",
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getObject("id", UUID.class));
                    m.put("code", rs.getString("code"));
                    m.put("subject", rs.getString("subject"));
                    m.put("category", rs.getString("category"));
                    m.put("status", rs.getString("status"));
                    m.put("unread", rs.getBoolean("user_unread"));
                    m.put("updatedAt", ts(rs.getTimestamp("updated_at")));
                    m.put("preview", previewText(rs.getString("last_body")));
                    return m;
                }, userId);
        long unread = rows.stream().filter(r -> Boolean.TRUE.equals(r.get("unread"))).count();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tickets", rows);
        out.put("unread", unread);
        return out;
    }

    /** How many of the customer's tickets have a reply they have not opened yet (the number on the Support tab). */
    public Map<String, Object> unreadForUser(UUID userId) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM support_tickets WHERE user_id = ? AND user_unread", Integer.class, userId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("unread", n == null ? 0 : n);
        return out;
    }

    /** One attached photo or voice note of the customer's own ticket, as base64. */
    public Map<String, Object> fileForUser(UUID userId, UUID fileId) {
        return loadFile("SELECT f.name, f.content_type, f.data FROM support_ticket_files f JOIN support_tickets t ON t.id = f.ticket_id WHERE f.id = ? AND t.user_id = ? AND NOT EXISTS (SELECT 1 FROM support_ticket_messages dm WHERE dm.id = f.message_id AND dm.deleted_at IS NOT NULL)", fileId, userId);
    }

    public Map<String, Object> fileForAdmin(UUID fileId) {
        return loadFile("SELECT f.name, f.content_type, f.data FROM support_ticket_files f WHERE f.id = ? AND NOT EXISTS (SELECT 1 FROM support_ticket_messages dm WHERE dm.id = f.message_id AND dm.deleted_at IS NOT NULL)", fileId);
    }

    public Map<String, Object> detailForUser(UUID userId, UUID id) {
        Map<String, Object> t = ownTicket(userId, id);
        jdbc.update("UPDATE support_tickets SET user_unread = FALSE WHERE id = ? AND user_unread", id);
        t.put("unread", false);
        t.put("messages", messages(id, userId, "USER", false));
        return t;
    }

    public Map<String, Object> userReply(UUID userId, UUID id, String message, List<FileIn> files) {
        Map<String, Object> t = ownTicket(userId, id);
        if ("CLOSED".equals(t.get("status"))) throw new IllegalArgumentException("This ticket is closed. Please open a new ticket.");
        String body = clean(message, 2000);
        final List<Stored> pics = decodeFiles(files);
        if (body.isEmpty() && pics.isEmpty()) throw new IllegalArgumentException("Please write your message, add a photo or record a voice note.");
        Integer recent = jdbc.queryForObject("SELECT COUNT(*) FROM support_ticket_messages WHERE sender_id = ? AND sender_role = 'USER' AND created_at > now() - interval '1 hour'",
                Integer.class, userId);
        if (recent != null && recent >= MAX_MESSAGES_PER_HOUR) throw new IllegalArgumentException("You have sent many messages. Please wait a little before sending more.");
        tx.executeWithoutResult(s -> {
            addMessage(id, "USER", userId, body, pics);
            jdbc.update("UPDATE support_tickets SET status = 'OPEN', admin_unread = TRUE, updated_at = now() WHERE id = ?", id);
        });
        alertAdmins("Reply on support ticket " + t.get("code"), body.isEmpty() ? (hasVoice(pics) ? "Sent a voice note." : "Sent a photo.") : snippet(body, 100));
        return detailForUser(userId, id);
    }

    public Map<String, Object> userClose(UUID userId, UUID id) {
        ownTicket(userId, id);
        jdbc.update("UPDATE support_tickets SET status = 'CLOSED', closed_at = now(), updated_at = now() WHERE id = ? AND status <> 'CLOSED'", id);
        return detailForUser(userId, id);
    }

    // ------------------------------------------------------------------ admin

    public Map<String, Object> summary() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("open", count("status = 'OPEN'"));
        out.put("answered", count("status = 'ANSWERED'"));
        out.put("closed", count("status = 'CLOSED'"));
        out.put("unread", count("admin_unread AND status <> 'CLOSED'"));
        return out;
    }

    public Map<String, Object> adminList(String status, String q, int page) {
        String st = status == null ? "OPEN" : status.trim().toUpperCase();
        List<Object> args = new ArrayList<>();
        StringBuilder where = new StringBuilder(" WHERE 1 = 1");
        if (Set.of("OPEN", "ANSWERED", "CLOSED").contains(st)) { where.append(" AND t.status = ?"); args.add(st); }
        String needle = q == null ? "" : q.trim();
        if (!needle.isEmpty()) {
            String like = "%" + needle.toLowerCase().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
            where.append(" AND (LOWER(t.code) LIKE ? OR LOWER(t.subject) LIKE ? OR LOWER(u.full_name) LIKE ? OR LOWER(u.email) LIKE ? OR u.phone LIKE ?)");
            args.add(like); args.add(like); args.add(like); args.add(like); args.add(like);
        }
        int p = Math.max(0, page);
        List<Object> listArgs = new ArrayList<>(args);
        listArgs.add(PAGE + 1);
        listArgs.add(p * PAGE);
        List<Map<String, Object>> rows = jdbc.query(
                "SELECT t.id, t.code, t.subject, t.category, t.status, t.admin_unread, t.updated_at, u.full_name, u.id AS uid, "
                        + "(SELECT COALESCE(NULLIF(CASE WHEN m.deleted_at IS NOT NULL THEN '[deleted]' ELSE m.body END, ''), (SELECT CASE WHEN f.content_type LIKE 'audio/%' THEN '[voice]' ELSE '[photo]' END FROM support_ticket_files f WHERE f.message_id = m.id ORDER BY f.created_at LIMIT 1), '') "
                        + "FROM support_ticket_messages m WHERE m.ticket_id = t.id ORDER BY m.created_at DESC LIMIT 1) AS last_body "
                        + "FROM support_tickets t JOIN users u ON u.id = t.user_id" + where
                        + " ORDER BY t.admin_unread DESC, t.updated_at DESC LIMIT ? OFFSET ?",
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getObject("id", UUID.class));
                    m.put("code", rs.getString("code"));
                    m.put("subject", rs.getString("subject"));
                    m.put("category", rs.getString("category"));
                    m.put("status", rs.getString("status"));
                    m.put("unread", rs.getBoolean("admin_unread"));
                    m.put("updatedAt", ts(rs.getTimestamp("updated_at")));
                    m.put("customerId", rs.getObject("uid", UUID.class));
                    m.put("customer", rs.getString("full_name"));
                    m.put("preview", previewText(rs.getString("last_body")));
                    return m;
                }, listArgs.toArray());
        boolean more = rows.size() > PAGE;
        if (more) rows = new ArrayList<>(rows.subList(0, PAGE));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tickets", rows);
        out.put("more", more);
        out.put("summary", summary());
        return out;
    }

    public Map<String, Object> adminDetail(UUID id) {
        return adminDetail(id, null);
    }

    public Map<String, Object> adminDetail(UUID id, User viewer) {
        Map<String, Object> t = jdbc.query(
                "SELECT t.id, t.code, t.subject, t.category, t.reference, t.status, t.created_at, t.updated_at, u.id AS uid, u.full_name, u.email, u.phone, u.account_number "
                        + "FROM support_tickets t JOIN users u ON u.id = t.user_id WHERE t.id = ?",
                rs -> {
                    if (!rs.next()) return null;
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getObject("id", UUID.class));
                    m.put("code", rs.getString("code"));
                    m.put("subject", rs.getString("subject"));
                    m.put("category", rs.getString("category"));
                    m.put("reference", rs.getString("reference"));
                    m.put("status", rs.getString("status"));
                    m.put("createdAt", ts(rs.getTimestamp("created_at")));
                    m.put("updatedAt", ts(rs.getTimestamp("updated_at")));
                    m.put("customerId", rs.getObject("uid", UUID.class));
                    m.put("customer", rs.getString("full_name"));
                    m.put("email", rs.getString("email"));
                    m.put("phone", rs.getString("phone"));
                    m.put("accountNumber", rs.getString("account_number"));
                    return m;
                }, id);
        if (t == null) throw new IllegalArgumentException("This ticket was not found.");
        jdbc.update("UPDATE support_tickets SET admin_unread = FALSE WHERE id = ? AND admin_unread", id);
        t.put("messages", messages(id, viewer == null ? null : viewer.getId(), "ADMIN", viewer != null && "SUPER_ADMIN".equals(viewer.getRole())));
        return t;
    }

    public Map<String, Object> adminReply(User admin, UUID id, String message, List<FileIn> files) {
        Map<String, Object> t = adminDetail(id);
        if ("CLOSED".equals(t.get("status"))) throw new IllegalArgumentException("This ticket is closed. Reopen it first to reply.");
        String body = clean(message, 2000);
        final List<Stored> pics = decodeFiles(files);
        if (body.isEmpty() && pics.isEmpty()) throw new IllegalArgumentException("Please write your reply, add a photo or record a voice note.");
        tx.executeWithoutResult(s -> {
            addMessage(id, "ADMIN", admin.getId(), body, pics);
            jdbc.update("UPDATE support_tickets SET status = 'ANSWERED', user_unread = TRUE, admin_unread = FALSE, updated_at = now() WHERE id = ?", id);
        });
        tellCustomer((UUID) t.get("customerId"), "Support replied to " + t.get("code"), body.isEmpty() ? (hasVoice(pics) ? "Support sent you a voice note." : "Support sent you a photo.") : snippet(body, 140));
        audit.record(admin, "SUPPORT", "TICKET_REPLY", "Replied to support ticket " + t.get("code"), id, String.valueOf(t.get("customer")), null, null);
        return adminDetail(id, admin);
    }

    /** status: CLOSED or OPEN (reopen). */
    public Map<String, Object> adminSetStatus(User admin, UUID id, String status) {
        Map<String, Object> t = adminDetail(id);
        boolean close = "CLOSED".equalsIgnoreCase(status);
        if (!close && !"OPEN".equalsIgnoreCase(status)) throw new IllegalArgumentException("Unknown status.");
        if (close) {
            jdbc.update("UPDATE support_tickets SET status = 'CLOSED', closed_at = now(), updated_at = now(), user_unread = TRUE WHERE id = ? AND status <> 'CLOSED'", id);
            tellCustomer((UUID) t.get("customerId"), "Support ticket " + t.get("code") + " closed", "Your ticket was closed. If you still need help, open a new ticket.");
        } else {
            jdbc.update("UPDATE support_tickets SET status = 'OPEN', closed_at = NULL, updated_at = now() WHERE id = ? AND status = 'CLOSED'", id);
        }
        audit.record(admin, "SUPPORT", close ? "TICKET_CLOSED" : "TICKET_REOPENED", (close ? "Closed" : "Reopened") + " support ticket " + t.get("code"),
                id, String.valueOf(t.get("customer")), null, null);
        return adminDetail(id, admin);
    }

    /**
     * A locked customer wrote from the Account Locked screen. The account is found from the saved session (tokenUser), the account number or the
     * email/phone typed - and only a locked or deactivated customer account is accepted. The message becomes (or is added to) a support ticket.
     */
    public void lockedContact(UUID tokenUser, String accountNumber, String fullName, String contact, String message) {
        String name = clean(fullName, 80), how = clean(contact, 120), msg = clean(message, 1500);
        if (name.length() < 2) throw new IllegalArgumentException("Please enter your full name.");
        if (how.length() < 5) throw new IllegalArgumentException("Enter the email or phone number we can reach you on.");
        if (msg.length() < 5) throw new IllegalArgumentException("Please write your message.");
        String acc = accountNumber == null ? "" : accountNumber.trim();
        List<UUID> found = jdbc.query("SELECT id FROM users WHERE role = 'USER' AND (locked = TRUE OR active = FALSE) "
                        + "AND (id = ? OR (? <> '' AND account_number = ?) OR lower(email) = lower(?) OR phone = ?) LIMIT 1",
                (rs, i) -> rs.getObject("id", UUID.class), tokenUser == null ? new UUID(0L, 0L) : tokenUser, acc, acc, how, how);
        if (found.isEmpty()) throw new IllegalArgumentException("We could not find a locked account with these details. Please email support@deenwallapp.com.");
        UUID userId = found.get(0);
        String body = "ACCOUNT LOCKED - sent from the lock screen.\nName: " + name + "\nReach me on: " + how + "\n\n" + msg;
        final String subject = "Account locked - please help";
        List<UUID> open = jdbc.query("SELECT id FROM support_tickets WHERE user_id = ? AND status <> 'CLOSED' AND subject = ? LIMIT 1",
                (rs, i) -> rs.getObject("id", UUID.class), userId, subject);
        if (open.isEmpty()) create(userId, subject, "ACCOUNT", null, body, List.of());
        else userReply(userId, open.get(0), body, List.of());
    }

    /** Profile photos of everyone who wrote in this customer's ticket: sender id -> photo (data URL). People without a photo are left out. */
    public Map<String, Object> avatarsForUser(UUID userId, UUID ticketId) {
        ownTicket(userId, ticketId);
        List<UUID> ids = jdbc.query("SELECT DISTINCT sender_id FROM support_ticket_messages WHERE ticket_id = ? AND sender_id IS NOT NULL",
                (rs, i) -> rs.getObject("sender_id", UUID.class), ticketId);
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : photos.getMany(ids).entrySet()) {
            Object img = ((Map<?, ?>) e.getValue()).get("image");
            if (img != null) out.put(e.getKey(), img);
        }
        return out;
    }

    /** The customer deletes one of the messages of their own ticket: for themselves only, or for everyone (own messages only). */
    public Map<String, Object> userDeleteMessage(UUID userId, UUID ticketId, UUID messageId, boolean everyone) {
        ownTicket(userId, ticketId);
        deleteMessage(ticketId, messageId, "USER", userId, everyone, false);
        return detailForUser(userId, ticketId);
    }

    /** An admin deletes a message: for themselves only, or for everyone (own replies; the Super Admin can remove any support reply). */
    public Map<String, Object> adminDeleteMessage(User admin, UUID ticketId, UUID messageId, boolean everyone) {
        Map<String, Object> t = adminDetail(ticketId);
        if (deleteMessage(ticketId, messageId, "ADMIN", admin.getId(), everyone, "SUPER_ADMIN".equals(admin.getRole()))) {
            audit.record(admin, "SUPPORT", everyone ? "TICKET_MESSAGE_DELETED_FOR_ALL" : "TICKET_MESSAGE_DELETED_FOR_SELF",
                    "Deleted a message " + (everyone ? "for everyone" : "for themselves") + " in support ticket " + t.get("code") + " (message " + messageId + ")",
                    ticketId, String.valueOf(t.get("customer")), null, null);
        }
        return adminDetail(ticketId, admin);
    }

    private boolean deleteMessage(UUID ticketId, UUID messageId, String role, UUID viewerId, boolean everyone, boolean superAdmin) {
        List<Map<String, Object>> rows = jdbc.query("SELECT sender_role, sender_id, deleted_at, created_at FROM support_ticket_messages WHERE id = ? AND ticket_id = ?",
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("role", rs.getString("sender_role"));
                    m.put("sender", rs.getObject("sender_id", UUID.class));
                    m.put("deleted", rs.getTimestamp("deleted_at") != null);
                    m.put("at", rs.getTimestamp("created_at"));
                    return m;
                }, messageId, ticketId);
        if (rows.isEmpty()) throw new IllegalArgumentException("This message was not found.");
        Map<String, Object> m = rows.get(0);
        if (Boolean.TRUE.equals(m.get("deleted"))) return false;
        if (!withinDeleteWindow((Timestamp) m.get("at"))) throw new IllegalArgumentException("A message can be deleted only within 1 hour of sending it.");
        if (everyone) {
            if (!canDeleteForAll(role, viewerId, superAdmin, String.valueOf(m.get("role")), (UUID) m.get("sender")))
                throw new IllegalArgumentException("You can delete for everyone only the messages you sent.");
            jdbc.update("UPDATE support_ticket_messages SET deleted_at = now(), deleted_by = ? WHERE id = ? AND deleted_at IS NULL", viewerId, messageId);
        } else {
            jdbc.update("INSERT INTO support_message_hides (message_id, user_id) VALUES (?, ?) ON CONFLICT DO NOTHING", messageId, viewerId);
        }
        return true;
    }

    /** Messages (for me or for everyone) can be deleted only during the first hour after they were sent. */
    private static boolean withinDeleteWindow(Timestamp at) {
        return at != null && at.toInstant().isAfter(Instant.now().minusSeconds(3600));
    }

    private static boolean canDeleteForAll(String viewerRole, UUID viewerId, boolean superAdmin, String senderRole, UUID senderId) {
        if (!viewerRole.equals(senderRole)) return false;
        if ("USER".equals(viewerRole)) return viewerId != null && viewerId.equals(senderId);
        return superAdmin || (viewerId != null && viewerId.equals(senderId));
    }

    // ------------------------------------------------------------------ helpers

    private Map<String, Object> ownTicket(UUID userId, UUID id) {
        Map<String, Object> t = jdbc.query("SELECT id, code, subject, category, reference, status, created_at, updated_at FROM support_tickets WHERE id = ? AND user_id = ?",
                rs -> {
                    if (!rs.next()) return null;
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getObject("id", UUID.class));
                    m.put("code", rs.getString("code"));
                    m.put("subject", rs.getString("subject"));
                    m.put("category", rs.getString("category"));
                    m.put("reference", rs.getString("reference"));
                    m.put("status", rs.getString("status"));
                    m.put("createdAt", ts(rs.getTimestamp("created_at")));
                    m.put("updatedAt", ts(rs.getTimestamp("updated_at")));
                    return m;
                }, id, userId);
        if (t == null) throw new IllegalArgumentException("This ticket was not found.");
        return t;
    }

    private List<Map<String, Object>> messages(UUID ticketId, UUID viewerId, String viewerRole, boolean superAdmin) {
        Map<UUID, List<Map<String, Object>>> pics = new HashMap<>();
        jdbc.query("SELECT id, message_id, name, content_type, size_bytes, duration_ms, waveform FROM support_ticket_files WHERE ticket_id = ? ORDER BY created_at, name",
                (RowCallbackHandler) rs -> {
                    Map<String, Object> f = new LinkedHashMap<>();
                    f.put("id", rs.getObject("id", UUID.class));
                    f.put("name", rs.getString("name"));
                    f.put("type", rs.getString("content_type"));
                    f.put("size", rs.getInt("size_bytes"));
                    int ms = rs.getInt("duration_ms");
                    if (!rs.wasNull()) f.put("durationMs", ms);
                    String wf = rs.getString("waveform");
                    if (wf != null) f.put("waveform", wf);
                    pics.computeIfAbsent(rs.getObject("message_id", UUID.class), k -> new ArrayList<>()).add(f);
                }, ticketId);
        final UUID viewer = viewerId == null ? new UUID(0L, 0L) : viewerId;
        return jdbc.query("SELECT id, sender_role, sender_id, body, created_at, deleted_at FROM support_ticket_messages WHERE ticket_id = ? "
                        + "AND NOT EXISTS (SELECT 1 FROM support_message_hides h WHERE h.message_id = support_ticket_messages.id AND h.user_id = ?) ORDER BY created_at, id",
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    boolean deleted = rs.getTimestamp("deleted_at") != null;
                    m.put("id", rs.getObject("id", UUID.class));
                    m.put("from", rs.getString("sender_role"));
                    m.put("body", deleted ? "" : rs.getString("body"));
                    m.put("at", ts(rs.getTimestamp("created_at")));
                    m.put("files", deleted ? List.of() : pics.getOrDefault(rs.getObject("id", UUID.class), List.of()));
                    m.put("deleted", deleted);
                    boolean fresh = withinDeleteWindow(rs.getTimestamp("created_at"));
                    m.put("senderId", rs.getObject("sender_id", UUID.class));
                    m.put("canDelete", !deleted && fresh);
                    m.put("canDeleteAll", !deleted && fresh && canDeleteForAll(viewerRole, viewerId, superAdmin, rs.getString("sender_role"), rs.getObject("sender_id", UUID.class)));
                    return m;
                }, ticketId, viewer);
    }

    private void addMessage(UUID ticketId, String role, UUID senderId, String body, List<Stored> pics) {
        UUID mid = UUID.randomUUID();
        jdbc.update("INSERT INTO support_ticket_messages (id, ticket_id, sender_role, sender_id, body) VALUES (?, ?, ?, ?, ?)", mid, ticketId, role, senderId, body);
        for (Stored f : pics) {
            jdbc.update("INSERT INTO support_ticket_files (id, message_id, ticket_id, name, content_type, size_bytes, data, duration_ms, waveform) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    UUID.randomUUID(), mid, ticketId, f.name(), f.type(), f.bytes().length, f.bytes(), f.durationMs(), f.waveform());
        }
    }

    private Map<String, Object> loadFile(String sql, Object... args) {
        List<Map<String, Object>> rows = jdbc.query(sql, (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", rs.getString("name"));
            m.put("contentType", rs.getString("content_type"));
            m.put("data", Base64.getEncoder().encodeToString(rs.getBytes("data")));
            return m;
        }, args);
        if (rows.isEmpty()) throw new IllegalArgumentException("This file was not found.");
        return rows.get(0);
    }

    /** Photos (JPEG, PNG, WebP, at most 900 KB each) and one voice note per message (at most 1.2 MB, 3 minutes); at most 3 files in all. The kind is read from the bytes, not from what the app says. */
    private static List<Stored> decodeFiles(List<FileIn> in) {
        List<Stored> out = new ArrayList<>();
        if (in == null || in.isEmpty()) return out;
        if (in.size() > MAX_FILES) throw new IllegalArgumentException("You can add up to " + MAX_FILES + " photos to one message.");
        int voices = 0;
        for (FileIn f : in) {
            if (f == null || f.data() == null || f.data().isBlank()) continue;
            String d = f.data().trim();
            int comma = d.indexOf(',');
            if (d.startsWith("data:") && comma > 0) d = d.substring(comma + 1);
            if (d.length() > MAX_AUDIO_BYTES * 4L / 3 + 16) throw new IllegalArgumentException("A file is too large. Please choose a smaller one.");
            byte[] b;
            try {
                b = Base64.getMimeDecoder().decode(d);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("A file could not be read. Please try again.");
            }
            String type = imageType(b);
            Integer ms = null;
            if (type == null) {
                type = audioType(b);
                if (type == null) throw new IllegalArgumentException("Only photos (JPEG, PNG or WebP) and voice notes can be added.");
                if (++voices > 1) throw new IllegalArgumentException("You can send one voice note at a time.");
                if (b.length > MAX_AUDIO_BYTES) throw new IllegalArgumentException("That voice note is too long. Please record a shorter one.");
                ms = f.durationMs() == null ? 0 : Math.max(0, Math.min(MAX_AUDIO_MS, f.durationMs()));
            } else if (b.length > MAX_FILE_BYTES) {
                throw new IllegalArgumentException("A photo is too large. Please choose a smaller one.");
            }
            out.add(new Stored(fileName(f.name(), type), type, b, ms, ms == null ? null : cleanWaveform(f.waveform())));
        }
        return out;
    }

    /** The loudness bars from the recorder: 4 to 64 whole numbers 0-99 separated by commas. Anything else is dropped (the chat then draws a default shape). */
    private static String cleanWaveform(String w) {
        if (w == null || w.length() > 200 || !w.matches("[0-9]{1,2}(,[0-9]{1,2}){3,63}")) return null;
        return w;
    }

    private static String imageType(byte[] b) {
        if (b == null || b.length < 12) return null;
        if ((b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8 && (b[2] & 0xFF) == 0xFF) return "image/jpeg";
        if ((b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G') return "image/png";
        if (b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F' && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P') return "image/webp";
        return null;
    }

    /** Voice notes: WebM/Opus, Ogg, MP4/M4A, MP3 or AAC, recognised from the first bytes. */
    private static String audioType(byte[] b) {
        if (b == null || b.length < 12) return null;
        if ((b[0] & 0xFF) == 0x1A && (b[1] & 0xFF) == 0x45 && (b[2] & 0xFF) == 0xDF && (b[3] & 0xFF) == 0xA3) return "audio/webm";
        if (b[0] == 'O' && b[1] == 'g' && b[2] == 'g' && b[3] == 'S') return "audio/ogg";
        if (b[4] == 'f' && b[5] == 't' && b[6] == 'y' && b[7] == 'p') return "audio/mp4";
        if (b[0] == 'I' && b[1] == 'D' && b[2] == '3') return "audio/mpeg";
        if ((b[0] & 0xFF) == 0xFF && (b[1] & 0xF6) == 0xF0) return "audio/aac";
        if ((b[0] & 0xFF) == 0xFF && (b[1] & 0xE0) == 0xE0) return "audio/mpeg";
        return null;
    }

    private static boolean hasVoice(List<Stored> files) {
        for (Stored f : files) if (f.type().startsWith("audio/")) return true;
        return false;
    }

    private static String fileName(String name, String type) {
        if (type.startsWith("audio/")) {
            String aext = "audio/ogg".equals(type) ? ".ogg" : "audio/mp4".equals(type) ? ".m4a" : "audio/mpeg".equals(type) ? ".mp3" : "audio/aac".equals(type) ? ".aac" : ".webm";
            return "voice-note" + aext;
        }
        String ext = "image/png".equals(type) ? ".png" : "image/webp".equals(type) ? ".webp" : ".jpg";
        String n = name == null ? "" : name;
        int slash = Math.max(n.lastIndexOf('/'), n.lastIndexOf('\\'));
        if (slash >= 0) n = n.substring(slash + 1);
        n = n.replaceAll("[^A-Za-z0-9._ -]", "_").trim();
        if (n.length() > 60) n = n.substring(0, 60);
        return n.isEmpty() ? "photo" + ext : n;
    }

    private static String previewText(String body) {
        if ("[deleted]".equals(body)) return "Message deleted";
        if ("[voice]".equals(body)) return "Voice note";
        String s = snippet("[photo]".equals(body) ? "" : body, 80);
        return s.isEmpty() ? "Photo" : s;
    }

    private long count(String cond) {
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM support_tickets WHERE " + cond, Long.class);
        return n == null ? 0L : n;
    }

    private void alertAdmins(String title, String text) {
        try {
            adminAlerts.notifyAdmins(null, "messaging", "SUPPORT_TICKET", title, text);
        } catch (RuntimeException e) {
            log.warn("Could not alert admins about a support ticket: {}", e.toString());
        }
    }

    private void tellCustomer(UUID userId, String title, String text) {
        try {
            notifications.create(userId, "SUPPORT_REPLY", title, text, null, null);
            push.sendToUser(userId, title, text, Map.of("type", "SUPPORT_REPLY"));
        } catch (RuntimeException e) {
            log.warn("Could not notify a customer about a support ticket: {}", e.toString());
        }
    }

    private static String clean(String s, int max) {
        if (s == null) return "";
        String t = s.replace("\r\n", "\n").replaceAll("[\\p{Cntrl}&&[^\n]]", " ").replaceAll("\n{3,}", "\n\n").trim();
        return t.length() > max ? t.substring(0, max).trim() : t;
    }

    private static String snippet(String s, int max) {
        if (s == null) return "";
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() > max ? t.substring(0, max - 1).trim() + "…" : t;
    }

    private static Instant ts(Timestamp t) {
        return t == null ? null : t.toInstant();
    }
}
