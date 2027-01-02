package com.glr.deenwallet.kyc;

import com.glr.deenwallet.audit.AuditService;
import com.glr.deenwallet.notification.AdminAlertService;
import com.glr.deenwallet.notification.NotificationService;
import com.glr.deenwallet.notification.PushNotificationService;
import com.glr.deenwallet.user.User;
import com.glr.deenwallet.user.UserRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Requests an admin sends to a person, who answers them in the app with details and files:
 *  - kind ID: a verified customer whose ID has expired sends a new one (no need to start verification again). The admin accepts it and may set the new expiry date.
 *  - kind DETAILS: an agent with a Developer account sends more details about who they are and what they do (student, business, other) and a document,
 *    and the admin then sets the account type and the limits of the business wallet (daily amount it can receive, the most it can hold).
 * A limit only ever changes by an admin's decision.
 */
@Service
public class LimitProfileService {

    public static final int MAX_FILES = 3;
    public static final int MAX_BYTES = 2_000_000;
    /** SLE 10,000,000 in minor units: no daily limit an admin types may be above this. */
    public static final long MAX_LIMIT_MINOR = 1_000_000_000L;
    /** SLE 100,000,000 in minor units: the most a business wallet limit may be. */
    public static final long MAX_HOLD_MINOR = 10_000_000_000L;

    private static final Set<String> PROFILES = Set.of("BUSINESS", "STUDENT", "OTHER");

    @PersistenceContext
    private EntityManager em;

    private final KycCrypto crypto;
    private final KycLimitService limits;
    private final NotificationService notifications;
    private final PushNotificationService push;
    private final AdminAlertService adminAlerts;
    private final UserRepository users;
    private final AuditService audit;

    public LimitProfileService(KycCrypto crypto, KycLimitService limits, NotificationService notifications, PushNotificationService push,
                               AdminAlertService adminAlerts, UserRepository users, AuditService audit) {
        this.crypto = crypto;
        this.limits = limits;
        this.notifications = notifications;
        this.push = push;
        this.adminAlerts = adminAlerts;
        this.users = users;
        this.audit = audit;
    }

    // ---------------------------------------------------------------- helpers

    private static String iso(Object o) {
        if (o == null) return null;
        if (o instanceof Timestamp ts) return ts.toInstant().toString();
        if (o instanceof java.time.Instant i) return i.toString();
        if (o instanceof java.time.OffsetDateTime odt) return odt.toInstant().toString();
        return String.valueOf(o);
    }

    private static String clean(String s, int max) {
        String t = s == null ? "" : s.replaceAll("[\\p{Cntrl}<>]", " ").replaceAll("\\s+", " ").trim();
        return t.length() > max ? t.substring(0, max).trim() : t;
    }

    private static long toMinor(BigDecimal sle, String what) {
        if (sle == null || sle.signum() <= 0) throw new IllegalArgumentException("Enter " + what + ".");
        long minor;
        try { minor = sle.setScale(2, RoundingMode.HALF_UP).movePointRight(2).longValueExact(); }
        catch (ArithmeticException e) { throw new IllegalArgumentException("That amount is too large for " + what + "."); }
        if (minor < 1 || minor > MAX_LIMIT_MINOR) throw new IllegalArgumentException("Enter " + what + " between SLE 0.01 and SLE 10,000,000.");
        return minor;
    }

    /** The most the business wallet may hold: 0 means no limit. */
    private static long holdMinor(BigDecimal sle) {
        if (sle == null || sle.signum() < 0) throw new IllegalArgumentException("Enter how much the business wallet can hold (0 means no limit).");
        long minor;
        try { minor = sle.setScale(2, RoundingMode.HALF_UP).movePointRight(2).longValueExact(); }
        catch (ArithmeticException e) { throw new IllegalArgumentException("That amount is too large for the wallet limit."); }
        if (minor > MAX_HOLD_MINOR) throw new IllegalArgumentException("The wallet limit can be at most SLE 100,000,000.");
        return minor;
    }

    private static String contentTypeOf(byte[] b) {
        if (b.length > 5 && b[0] == '%' && b[1] == 'P' && b[2] == 'D' && b[3] == 'F' && b[4] == '-') return "application/pdf";
        if (b.length > 3 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8 && (b[2] & 0xFF) == 0xFF) return "image/jpeg";
        if (b.length > 8 && (b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G') return "image/png";
        if (b.length > 12 && b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F' && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P') return "image/webp";
        return null;
    }

    private static String fileName(String raw, String type) {
        String n = raw == null ? "" : raw.replaceAll("[\\p{Cntrl}\\\\/]", " ").replaceAll("\\s+", " ").trim();
        if (n.length() > 100) n = n.substring(n.length() - 100).trim();
        if (n.isEmpty()) n = "document";
        String ext = switch (type) { case "application/pdf" -> ".pdf"; case "image/png" -> ".png"; case "image/webp" -> ".webp"; default -> ".jpg"; };
        int dot = n.lastIndexOf('.');
        if (dot > 0 && dot >= n.length() - 6) n = n.substring(0, dot);
        return n + ext;
    }

    private void notifyUser(UUID userId, String type, String title, String message) {
        notifications.create(userId, type, title, message, null, null);
        Runnable send = () -> {
            try { push.sendToUser(userId, title, message, Map.of("type", type)); } catch (RuntimeException ignored) { /* a push problem never undoes the decision */ }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { send.run(); }
            });
        } else {
            send.run();
        }
    }

    private static String label(String profile) {
        return switch (profile == null ? "" : profile) { case "STUDENT" -> "student"; case "OTHER" -> "other"; default -> "business"; };
    }

    @SuppressWarnings("unchecked")
    private boolean hasBusinessAccount(UUID userId) {
        List<Object> r = em.createNativeQuery("SELECT status FROM business_accounts WHERE user_id = :u").setParameter("u", userId).getResultList();
        if (r.isEmpty()) return false;
        String s = String.valueOf(r.get(0));
        return "APPROVED".equals(s) || "SUSPENDED".equals(s);
    }

    /** The agent's business wallet terms, or null when there is no active Developer account. */
    @SuppressWarnings("unchecked")
    private Map<String, Object> businessOf(UUID userId) {
        List<Object[]> r = em.createNativeQuery("SELECT status, account_type, daily_limit_minor, max_balance_minor FROM business_accounts WHERE user_id = :u").setParameter("u", userId).getResultList();
        if (r.isEmpty()) return null;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("status", r.get(0)[0]);
        m.put("accountType", r.get(0)[1]);
        m.put("dailyLimitMinor", ((Number) r.get(0)[2]).longValue());
        m.put("holdLimitMinor", ((Number) r.get(0)[3]).longValue());
        return m;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> filesOf(UUID requestId) {
        List<Object[]> rows = em.createNativeQuery("SELECT id, name, content_type, size_bytes, created_at FROM limit_request_files WHERE request_id = :r ORDER BY created_at, name")
                .setParameter("r", requestId).getResultList();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object[] r : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", String.valueOf(r[0]));
            m.put("name", r[1]);
            m.put("contentType", r[2]);
            m.put("sizeBytes", ((Number) r[3]).longValue());
            m.put("createdAt", iso(r[4]));
            out.add(m);
        }
        return out;
    }

    private static final String REQ_COLS = "id, status, message, profile, school_or_employer, id_number_enc, reason, expected_monthly_minor, created_at, submitted_at, decided_at, decision_note, kind";

    private Map<String, Object> requestView(Object[] r, boolean forAdmin) {
        UUID id = UUID.fromString(String.valueOf(r[0]));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id.toString());
        m.put("kind", r[12]);
        m.put("status", r[1]);
        m.put("message", r[2]);
        m.put("profile", r[3]);
        m.put("schoolOrEmployer", r[4]);
        if (forAdmin && r[5] != null && crypto.isConfigured()) m.put("idNumber", crypto.decryptText(String.valueOf(r[5]), "limit-id:" + id));
        m.put("reason", r[6]);
        m.put("expectedMonthlyMinor", r[7] == null ? null : ((Number) r[7]).longValue());
        m.put("createdAt", iso(r[8]));
        m.put("submittedAt", iso(r[9]));
        m.put("decidedAt", iso(r[10]));
        m.put("decisionNote", r[11]);
        m.put("files", filesOf(id));
        return m;
    }

    @SuppressWarnings("unchecked")
    private Object[] latestRequest(UUID userId) {
        List<Object[]> rows = em.createNativeQuery("SELECT " + REQ_COLS + " FROM limit_requests WHERE user_id = :u AND status <> 'CANCELLED' ORDER BY created_at DESC LIMIT 1")
                .setParameter("u", userId).getResultList();
        return rows.isEmpty() ? null : rows.get(0);
    }

    // ---------------------------------------------------------------- the person who was asked (customer or agent)

    /** Their latest request, if any. */
    @Transactional(readOnly = true)
    public Map<String, Object> mine(UUID userId) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("verified", limits.isVerified(userId));
        Object[] r = latestRequest(userId);
        m.put("request", r == null ? null : requestView(r, false));
        return m;
    }

    /** The request waiting for this person's answer (id, kind), locked for the rest of the transaction. */
    @SuppressWarnings("unchecked")
    private Object[] openRequest(UUID userId) {
        List<Object[]> r = em.createNativeQuery("SELECT id, kind FROM limit_requests WHERE user_id = :u AND status = 'OPEN' FOR UPDATE").setParameter("u", userId).getResultList();
        if (r.isEmpty()) throw new IllegalStateException("There is nothing to update right now.");
        return r.get(0);
    }

    /** Adds a document (PDF or photo) to the request that is waiting for this person. */
    @Transactional
    public Map<String, Object> addFile(UUID userId, String name, String data) {
        if (!crypto.isConfigured()) throw new IllegalStateException("This is not available right now. Please try again later.");
        UUID reqId = UUID.fromString(String.valueOf(openRequest(userId)[0]));
        String b64 = data == null ? "" : data.trim();
        int comma = b64.indexOf(',');
        if (b64.startsWith("data:") && comma > 0) b64 = b64.substring(comma + 1);
        if (b64.isEmpty()) throw new IllegalArgumentException("Choose a file first.");
        if (b64.length() > MAX_BYTES / 3 * 4 + 16) throw new IllegalArgumentException("That file is too large. Each file can be at most 2 MB.");
        byte[] plain;
        try { plain = Base64.getDecoder().decode(b64.replaceAll("\\s", "")); }
        catch (IllegalArgumentException e) { throw new IllegalArgumentException("That file could not be read. Try another."); }
        if (plain.length == 0 || plain.length > MAX_BYTES) throw new IllegalArgumentException("That file is too large. Each file can be at most 2 MB.");
        String type = contentTypeOf(plain);
        if (type == null) throw new IllegalArgumentException("Only PDF files and photos (JPEG, PNG or WebP) are allowed.");
        long have = ((Number) em.createNativeQuery("SELECT COUNT(*) FROM limit_request_files WHERE request_id = :r").setParameter("r", reqId).getSingleResult()).longValue();
        if (have >= MAX_FILES) throw new IllegalArgumentException("You can add up to " + MAX_FILES + " files. Remove one to add another.");
        UUID fid = UUID.randomUUID();
        em.createNativeQuery("INSERT INTO limit_request_files (id, request_id, name, content_type, size_bytes, data) VALUES (:id, :r, :n, :ct, :sz, :d)")
                .setParameter("id", fid).setParameter("r", reqId).setParameter("n", fileName(name, type)).setParameter("ct", type)
                .setParameter("sz", plain.length).setParameter("d", crypto.encrypt(plain, "limit-file:" + reqId + ":" + fid)).executeUpdate();
        return mine(userId);
    }

    @Transactional
    public Map<String, Object> removeFile(UUID userId, UUID fileId) {
        UUID reqId = UUID.fromString(String.valueOf(openRequest(userId)[0]));
        em.createNativeQuery("DELETE FROM limit_request_files WHERE id = :f AND request_id = :r").setParameter("f", fileId).setParameter("r", reqId).executeUpdate();
        return mine(userId);
    }

    /** Sends the answer. For an ID request only the new ID files are needed; for a details request the answers below are needed too. */
    @Transactional
    public Map<String, Object> submit(UUID userId, String profile, String school, String idNumber, String reason, BigDecimal monthlyAmount) {
        if (!crypto.isConfigured()) throw new IllegalStateException("This is not available right now. Please try again later.");
        Object[] open = openRequest(userId);
        UUID reqId = UUID.fromString(String.valueOf(open[0]));
        boolean idRequest = "ID".equals(String.valueOf(open[1]));
        long files = ((Number) em.createNativeQuery("SELECT COUNT(*) FROM limit_request_files WHERE request_id = :r").setParameter("r", reqId).getSingleResult()).longValue();
        User u = users.findById(userId).orElse(null);
        if (idRequest) {
            if (!limits.isVerified(userId)) throw new IllegalStateException("Your identity must be verified first.");
            if (files < 1) throw new IllegalArgumentException("Add a clear photo of your new ID first.");
            em.createNativeQuery("UPDATE limit_requests SET status = 'SUBMITTED', submitted_at = now() WHERE id = :id").setParameter("id", reqId).executeUpdate();
            adminAlerts.notifyAdmins(null, "kyc", "ID_UPDATE", "New ID received",
                    (u == null ? "A customer" : u.getFullName()) + " sent a new ID. Open KYC Verification and choose ID updates.");
            return mine(userId);
        }
        if (!hasBusinessAccount(userId)) throw new IllegalStateException("Your Developer account must be active first.");
        String p = profile == null ? "" : profile.trim().toUpperCase(java.util.Locale.ROOT);
        if (!PROFILES.contains(p)) throw new IllegalArgumentException("Choose whether you are a student, a business or something else.");
        String sch = clean(school, 150);
        String idn = clean(idNumber, 60);
        String why = clean(reason, 600);
        if (sch.length() < 2) throw new IllegalArgumentException(p.equals("STUDENT") ? "Enter the name of your school or university." : "Enter the name of your school, employer or business.");
        if ("STUDENT".equals(p) && idn.length() < 3) throw new IllegalArgumentException("Enter your student ID number.");
        if (!idn.isEmpty() && idn.length() < 3) throw new IllegalArgumentException("Enter the ID number as it is written on your card.");
        if (why.length() < 10) throw new IllegalArgumentException("Tell us a little more about why you need a higher limit.");
        long monthly = toMinor(monthlyAmount, "how much you expect to send or receive each month");
        if (files < 1) throw new IllegalArgumentException("Add at least one supporting document (for example a student card, admission letter or business paper).");
        em.createNativeQuery("UPDATE limit_requests SET status = 'SUBMITTED', profile = :p, school_or_employer = :s, id_number_enc = :i, reason = :w, expected_monthly_minor = :m, submitted_at = now() WHERE id = :id")
                .setParameter("p", p).setParameter("s", sch).setParameter("i", idn.isEmpty() ? null : crypto.encryptText(idn, "limit-id:" + reqId))
                .setParameter("w", why).setParameter("m", monthly).setParameter("id", reqId).executeUpdate();
        adminAlerts.notifyAdmins(userId, "agents", "AGENT_DETAILS", "Agent sent more details",
                (u == null ? "An agent" : u.getFullName()) + " sent more details to raise their business limit. Open Agents, choose this agent and open Developer account.");
        return mine(userId);
    }

    // ---------------------------------------------------------------- admin

    /** The requests of one person (newest first), their business wallet terms (agents) and the expiry date of their verified ID (customers). */
    @Transactional(readOnly = true)
    @SuppressWarnings("unchecked")
    public Map<String, Object> adminView(UUID userId) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("verified", limits.isVerified(userId));
        List<Object> exp = em.createNativeQuery("SELECT document_expiry_date FROM kyc_submissions WHERE user_id = :u AND status = 'APPROVED' ORDER BY updated_at DESC LIMIT 1")
                .setParameter("u", userId).getResultList();
        m.put("idExpiry", exp.isEmpty() || exp.get(0) == null ? null : String.valueOf(exp.get(0)));
        m.put("business", businessOf(userId));
        List<Object[]> rows = em.createNativeQuery("SELECT " + REQ_COLS + " FROM limit_requests WHERE user_id = :u AND status <> 'CANCELLED' ORDER BY created_at DESC LIMIT 6")
                .setParameter("u", userId).getResultList();
        List<Map<String, Object>> reqs = new ArrayList<>();
        for (Object[] r : rows) reqs.add(requestView(r, true));
        m.put("requests", reqs);
        return m;
    }

    /** Asks for something. kind ID: a verified customer is asked for a new ID. kind DETAILS: an agent with an active Developer account is asked for more details. One request waits at a time. */
    @Transactional
    public Map<String, Object> askMore(User admin, UUID userId, String kind, String message) {
        String k = kind == null ? "" : kind.trim().toUpperCase(java.util.Locale.ROOT);
        if (!"ID".equals(k) && !"DETAILS".equals(k)) throw new IllegalArgumentException("Unknown request.");
        if ("ID".equals(k) && !limits.isVerified(userId)) throw new IllegalStateException("Only a customer whose identity is verified can be asked for a new ID.");
        if ("DETAILS".equals(k) && !hasBusinessAccount(userId)) throw new IllegalStateException("This agent has no active Developer account.");
        User target = users.findById(userId).orElseThrow(() -> new IllegalArgumentException("Person not found."));
        String msg = clean(message, 400);
        if (msg.length() < 5) throw new IllegalArgumentException("Write what should be sent (at least 5 characters).");
        try {
            em.createNativeQuery("INSERT INTO limit_requests (id, user_id, status, message, requested_by, kind) VALUES (:id, :u, 'OPEN', :m, :by, :k)")
                    .setParameter("id", UUID.randomUUID()).setParameter("u", userId).setParameter("m", msg).setParameter("by", admin.getId()).setParameter("k", k).executeUpdate();
            em.flush();
        } catch (DataIntegrityViolationException e) {
            throw new IllegalStateException("This person already has a request waiting.");
        }
        if ("ID".equals(k)) {
            audit.record(admin, "KYC", "ID_UPDATE_REQUESTED", "Asked a verified customer for a new ID", userId, target.getFullName(), null, null);
            notifyUser(userId, "ID_UPDATE_REQUEST", "Please send your new ID", msg + " Open Verify your KYC in the menu to send it.");
        } else {
            audit.record(admin, "AGENTS", "AGENT_DETAILS_REQUESTED", "Asked an agent for more details to update their business limits", userId, target.getFullName(), null, null);
            notifyUser(userId, "LIMIT_DETAILS_REQUEST", "More details needed", msg + " Open Limits in the Agents app to send them.");
        }
        return adminView(userId);
    }

    /**
     * Decides a request that was sent back. APPROVE: for an ID request the admin may set the new expiry date; for a details request the admin sets the account type and limits.
     * DECLINE needs a reason. CANCEL withdraws a request that is still waiting for the person.
     */
    @Transactional
    @SuppressWarnings("unchecked")
    public Map<String, Object> decide(User admin, UUID requestId, String action, String note, String profile, BigDecimal daily, BigDecimal hold, String expiry) {
        List<Object[]> rows = em.createNativeQuery("SELECT user_id, status, kind FROM limit_requests WHERE id = :i FOR UPDATE").setParameter("i", requestId).getResultList();
        if (rows.isEmpty()) throw new IllegalArgumentException("That request was not found.");
        UUID userId = UUID.fromString(String.valueOf(rows.get(0)[0]));
        String status = String.valueOf(rows.get(0)[1]);
        boolean idRequest = "ID".equals(String.valueOf(rows.get(0)[2]));
        String a = action == null ? "" : action.trim().toUpperCase(java.util.Locale.ROOT);
        String why = clean(note, 300);
        User target = users.findById(userId).orElse(null);
        String who = target == null ? "a person" : target.getFullName();
        String area = idRequest ? "KYC" : "AGENTS";
        switch (a) {
            case "CANCEL" -> {
                if (!"OPEN".equals(status)) throw new IllegalStateException("Only a request that is still waiting for the person can be cancelled.");
                em.createNativeQuery("UPDATE limit_requests SET status = 'CANCELLED', decided_by = :by, decided_at = now() WHERE id = :i").setParameter("by", admin.getId()).setParameter("i", requestId).executeUpdate();
                em.createNativeQuery("DELETE FROM limit_request_files WHERE request_id = :i").setParameter("i", requestId).executeUpdate();
                audit.record(admin, area, "REQUEST_CANCELLED", "Cancelled a request for " + (idRequest ? "a new ID" : "more details"), userId, who, null, null);
            }
            case "APPROVE" -> {
                if (!"SUBMITTED".equals(status)) throw new IllegalStateException("This request was already handled.");
                if (idRequest) {
                    acceptNewId(admin, userId, who, expiry);
                } else {
                    applyBusinessLimits(admin, userId, who, profile, daily, hold, why);
                }
                em.createNativeQuery("UPDATE limit_requests SET status = 'APPROVED', decided_by = :by, decided_at = now(), decision_note = :n WHERE id = :i")
                        .setParameter("by", admin.getId()).setParameter("n", why.isEmpty() ? null : why).setParameter("i", requestId).executeUpdate();
                audit.record(admin, area, "REQUEST_APPROVED", "Approved a request for " + (idRequest ? "a new ID" : "more details"), userId, who, null, null);
            }
            case "DECLINE" -> {
                if (!"SUBMITTED".equals(status)) throw new IllegalStateException("This request was already handled.");
                if (why.length() < 5) throw new IllegalArgumentException("Write the reason (at least 5 characters). They will see it.");
                em.createNativeQuery("UPDATE limit_requests SET status = 'DECLINED', decided_by = :by, decided_at = now(), decision_note = :n WHERE id = :i")
                        .setParameter("by", admin.getId()).setParameter("n", why).setParameter("i", requestId).executeUpdate();
                audit.record(admin, area, "REQUEST_DECLINED", "Declined a request for " + (idRequest ? "a new ID" : "more details"), userId, who, null, null);
                if (idRequest) {
                    // The customer can answer again straight away: a new request opens with the reason.
                    em.createNativeQuery("INSERT INTO limit_requests (id, user_id, status, message, requested_by, kind) VALUES (:id, :u, 'OPEN', :m, :by, 'ID')")
                            .setParameter("id", UUID.randomUUID()).setParameter("u", userId).setParameter("m", "Your new ID was not accepted: " + why).setParameter("by", admin.getId()).executeUpdate();
                    notifyUser(userId, "ID_UPDATE_DECLINED", "New ID not accepted", "Reason: " + why + " Open Verify your KYC in the menu to send it again.");
                } else notifyUser(userId, "LIMIT_REQUEST_DECLINED", "Limit update not approved", "Your limits stay as they are. Reason: " + why);
            }
            default -> throw new IllegalArgumentException("Unknown action.");
        }
        return adminView(userId);
    }

    /** The new ID was checked: optionally record its expiry date, and tell the customer. */
    private void acceptNewId(User admin, UUID userId, String who, String expiry) {
        String e = expiry == null ? "" : expiry.trim();
        if (!e.isEmpty()) {
            java.time.LocalDate d;
            try { d = java.time.LocalDate.parse(e); }
            catch (java.time.format.DateTimeParseException ex) { throw new IllegalArgumentException("Write the expiry date like 2031-05-20, or leave it empty."); }
            java.time.LocalDate today = java.time.LocalDate.now();
            if (!d.isAfter(today)) throw new IllegalArgumentException("That expiry date has already passed.");
            if (d.isAfter(today.plusYears(25))) throw new IllegalArgumentException("The expiry date looks wrong. Please check it.");
            em.createNativeQuery("UPDATE kyc_submissions SET document_expiry_date = :d WHERE user_id = :u AND status = 'APPROVED'").setParameter("d", d).setParameter("u", userId).executeUpdate();
        }
        notifyUser(userId, "ID_UPDATE_ACCEPTED", "New ID accepted", "Thank you. We received your new ID and your account stays verified.");
    }

    /** Sets the account type and the business wallet limits of an agent, and tells the agent. */
    private void applyBusinessLimits(User admin, UUID userId, String who, String profile, BigDecimal daily, BigDecimal hold, String note) {
        String p = profile == null ? "" : profile.trim().toUpperCase(java.util.Locale.ROOT);
        if (!PROFILES.contains(p)) throw new IllegalArgumentException("Choose the account type.");
        long d = toMinor(daily, "the daily limit");
        long h = holdMinor(hold);
        int n = em.createNativeQuery("UPDATE business_accounts SET account_type = :p, daily_limit_minor = :d, max_balance_minor = :h, updated_at = now() WHERE user_id = :u AND status IN ('APPROVED', 'SUSPENDED')")
                .setParameter("p", p).setParameter("d", d).setParameter("h", h).setParameter("u", userId).executeUpdate();
        if (n == 0) throw new IllegalStateException("This agent has no active Developer account.");
        audit.record(admin, "AGENTS", "AGENT_LIMITS_SET", "Set a " + label(p) + " account's business limits to SLE " + KycLimitService.sle(d) + " a day and "
                + (h > 0 ? "SLE " + KycLimitService.sle(h) + " in the wallet" : "no wallet limit"), userId, who, note.isEmpty() ? null : note, null);
        notifyUser(userId, "LIMITS_UPDATED", "Your business limits were updated", "You can now receive up to SLE " + KycLimitService.sle(d) + " a day, and your business wallet can hold "
                + (h > 0 ? "up to SLE " + KycLimitService.sle(h) : "any amount") + ".");
    }

    /** One document, decrypted. Every time an admin opens or downloads one it is recorded in the audit log. */
    @Transactional
    @SuppressWarnings("unchecked")
    public Map<String, String> adminFile(User admin, UUID requestId, UUID fileId) {
        List<Object[]> rows = em.createNativeQuery("SELECT f.name, f.content_type, f.data, r.user_id FROM limit_request_files f JOIN limit_requests r ON r.id = f.request_id WHERE f.id = :f AND r.id = :r")
                .setParameter("f", fileId).setParameter("r", requestId).getResultList();
        if (rows.isEmpty()) throw new IllegalArgumentException("That file was not found.");
        byte[] plain = crypto.decrypt((byte[]) rows.get(0)[2], "limit-file:" + requestId + ":" + fileId);
        UUID owner = UUID.fromString(String.valueOf(rows.get(0)[3]));
        audit.record(admin, "KYC", "REQUEST_DOC_VIEWED", "Opened a document sent in answer to a request", owner, null, null, null);
        Map<String, String> out = new LinkedHashMap<>();
        out.put("name", String.valueOf(rows.get(0)[0]));
        out.put("contentType", String.valueOf(rows.get(0)[1]));
        out.put("data", Base64.getEncoder().encodeToString(plain));
        return out;
    }
}
