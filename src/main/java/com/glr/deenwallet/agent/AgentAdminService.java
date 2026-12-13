package com.glr.deenwallet.agent;

import com.glr.deenwallet.audit.AuditService;
import com.glr.deenwallet.kyc.KycCrypto;
import com.glr.deenwallet.admin.AdminService;
import com.glr.deenwallet.user.PersonName;
import com.glr.deenwallet.user.User;
import com.glr.deenwallet.user.UserRepository;
import com.glr.deenwallet.wallet.WalletMailer;
import com.glr.deenwallet.wallet.WalletService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/** The Agents menu of the Admin app: review sign-ups (details, ID number, ID photos), approve, reject, suspend or reinstate, and manage the account. */
@Service
public class AgentAdminService {

    private static final int PAGE = 25;

    @PersistenceContext
    private EntityManager em;

    private final TransactionTemplate tx;
    private final KycCrypto crypto;
    private final AuditService audit;
    private final WalletService wallet;
    private final AdminService adminService;
    private final UserRepository users;
    private final WalletMailer mailer;

    public AgentAdminService(TransactionTemplate tx, KycCrypto crypto, AuditService audit, WalletService wallet,
                             AdminService adminService, UserRepository users, WalletMailer mailer) {
        this.tx = tx;
        this.crypto = crypto;
        this.audit = audit;
        this.wallet = wallet;
        this.adminService = adminService;
        this.users = users;
        this.mailer = mailer;
    }

    private static String iso(Object o) {
        if (o == null) return null;
        if (o instanceof Timestamp ts) return ts.toInstant().toString();
        if (o instanceof java.time.Instant i) return i.toString();
        if (o instanceof java.time.OffsetDateTime odt) return odt.toInstant().toString();
        return String.valueOf(o);
    }

    private User agentUser(UUID id) {
        User u = users.findById(id).orElseThrow(() -> new IllegalArgumentException("Agent not found."));
        if (!"AGENT".equals(u.getRole())) throw new IllegalArgumentException("Agent not found.");
        return u;
    }

    /** action: ACTIVATE, DEACTIVATE, UNLOCK, RESET_LOGIN or VERIFY_EMAIL. */
    public Map<String, Object> account(User me, UUID id, String action) {
        User u = agentUser(id);
        String a = action == null ? "" : action.trim().toUpperCase(Locale.ROOT);
        String what;
        switch (a) {
            case "ACTIVATE": adminService.toggleUserActive(id, true); what = "Activated an agent account"; break;
            case "DEACTIVATE": adminService.toggleUserActive(id, false); what = "Deactivated an agent account"; break;
            case "UNLOCK": adminService.unlockUser(id); what = "Unlocked an agent account"; break;
            case "RESET_LOGIN": adminService.resetLoginProtection(id); what = "Reset an agent's login protection"; break;
            case "VERIFY_EMAIL":
                if (!u.isEmailVerified()) { u.setEmailVerified(true); users.save(u); }
                what = "Verified an agent's email";
                break;
            default: throw new IllegalArgumentException("Unknown action.");
        }
        audit.record(me, "AGENTS", "AGENT_" + a, what, id, u.getFullName(), null, null);
        return detail(id);
    }

    /** Changes an agent's name, email or phone. A new email has to be confirmed again (the agent signs in with a code sent to it). */
    public Map<String, Object> contact(User me, UUID id, String fullName, String rawEmail, String rawPhone) {
        User u = agentUser(id);
        String email = rawEmail == null ? "" : rawEmail.trim().toLowerCase(Locale.ROOT);
        if (!email.matches("^[^@\\s<>]+@[^@\\s<>]+\\.[^@\\s<>]+$") || email.length() > 150) throw new IllegalArgumentException("Enter a valid email address.");
        String phone = rawPhone == null ? "" : rawPhone.trim();
        if (!phone.matches("^\\+232\\d{8}$")) throw new IllegalArgumentException("Phone must be in the format +232XXXXXXXX.");
        String name = PersonName.require(fullName);
        if (name.length() > 100 || name.contains("<") || name.contains(">")) throw new IllegalArgumentException("Enter a valid full name.");
        users.findByEmailAndRole(email, "AGENT").filter(x -> !x.getId().equals(id)).ifPresent(x -> { throw new IllegalArgumentException("Email already registered"); });
        users.findByPhoneAndRole(phone, "AGENT").filter(x -> !x.getId().equals(id)).ifPresent(x -> { throw new IllegalArgumentException("Phone number already registered"); });
        boolean emailChanged = !email.equalsIgnoreCase(u.getEmail());
        u.setFullName(name);
        u.setEmail(email);
        u.setPhone(phone);
        if (emailChanged) u.setEmailVerified(false);
        users.save(u);
        audit.record(me, "AGENTS", "AGENT_CONTACT", "Changed an agent's details", id, name, null, null);
        return detail(id);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> summary() {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String s : List.of("pending", "approved", "rejected", "suspended")) out.put(s, 0L);
        for (Object[] r : (List<Object[]>) em.createNativeQuery("SELECT status, COUNT(*) FROM agent_profiles GROUP BY status").getResultList()) {
            out.put(String.valueOf(r[0]).toLowerCase(Locale.ROOT), ((Number) r[1]).longValue());
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> list(String status, String q, int page) {
        String st = status == null ? "ALL" : status.trim().toUpperCase(Locale.ROOT);
        boolean filter = List.of("PENDING", "APPROVED", "REJECTED", "SUSPENDED").contains(st);
        String needle = q == null ? "" : q.trim().toLowerCase(Locale.ROOT);
        boolean search = !needle.isEmpty();
        String like = "%" + needle.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
        StringBuilder sql = new StringBuilder("SELECT CAST(u.id AS text), u.full_name, u.phone, u.email, p.shop_name, p.city, p.status, p.created_at, u.email_verified, u.active, u.locked "
                + "FROM agent_profiles p JOIN users u ON u.id = p.user_id WHERE 1 = 1");
        if (filter) sql.append(" AND p.status = :st");
        if (search) sql.append(" AND (lower(u.full_name) LIKE :q ESCAPE '\\' OR u.phone LIKE :q ESCAPE '\\' OR lower(u.email) LIKE :q ESCAPE '\\' OR lower(p.shop_name) LIKE :q ESCAPE '\\')");
        sql.append(" ORDER BY p.created_at DESC LIMIT :lim OFFSET :off");
        jakarta.persistence.Query query = em.createNativeQuery(sql.toString());
        if (filter) query.setParameter("st", st);
        if (search) query.setParameter("q", like);
        int p = Math.max(0, page);
        query.setParameter("lim", PAGE + 1).setParameter("off", p * PAGE);
        List<Object[]> rows = query.getResultList();
        List<Map<String, Object>> items = new ArrayList<>();
        for (int i = 0; i < rows.size() && i < PAGE; i++) {
            Object[] r = rows.get(i);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r[0]);
            m.put("fullName", r[1]);
            m.put("phone", r[2]);
            m.put("email", r[3]);
            m.put("shopName", r[4]);
            m.put("city", r[5]);
            m.put("status", r[6]);
            m.put("createdAt", r[7] instanceof Timestamp ts ? ts.toInstant().toString() : String.valueOf(r[7]));
            m.put("emailVerified", Boolean.TRUE.equals(r[8]));
            m.put("active", !Boolean.FALSE.equals(r[9]));
            m.put("locked", Boolean.TRUE.equals(r[10]));
            items.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("hasMore", rows.size() > PAGE);
        return out;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> detail(UUID id) {
        List<Object[]> rows = em.createNativeQuery("SELECT p.status, p.shop_name, p.address, p.city, p.id_type, p.id_number_enc, p.reject_reason, rv.full_name, p.reviewed_at, p.created_at, "
                + "u.full_name, u.phone, u.email, u.email_verified, u.account_number, u.active, u.locked, u.login_failed_attempts, u.login_locked_until, u.pin_attempts "
                + "FROM agent_profiles p JOIN users u ON u.id = p.user_id LEFT JOIN users rv ON rv.id = p.reviewed_by WHERE p.user_id = :id")
                .setParameter("id", id).getResultList();
        if (rows.isEmpty()) throw new IllegalArgumentException("Agent application not found.");
        Object[] r = rows.get(0);
        String idNumber;
        try {
            idNumber = crypto.decryptText(String.valueOf(r[5]), "agent-id:" + id);
        } catch (RuntimeException e) {
            idNumber = "(could not be read)";
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id.toString());
        m.put("status", r[0]);
        m.put("shopName", r[1]);
        m.put("address", r[2]);
        m.put("city", r[3]);
        m.put("idType", r[4]);
        m.put("idNumber", idNumber);
        m.put("rejectReason", r[6]);
        m.put("reviewedBy", r[7]);
        m.put("reviewedAt", r[8] instanceof Timestamp ts ? ts.toInstant().toString() : null);
        m.put("createdAt", r[9] instanceof Timestamp ts2 ? ts2.toInstant().toString() : null);
        m.put("fullName", r[10]);
        m.put("phone", r[11]);
        m.put("email", r[12]);
        m.put("emailVerified", Boolean.TRUE.equals(r[13]));
        m.put("accountNumber", r[14]);
        m.put("active", !Boolean.FALSE.equals(r[15]));
        m.put("locked", Boolean.TRUE.equals(r[16]));
        m.put("loginFailedAttempts", r[17] == null ? 0 : ((Number) r[17]).intValue());
        m.put("loginLockedUntil", iso(r[18]));
        m.put("pinAttempts", r[19] == null ? 0 : ((Number) r[19]).intValue());
        Object[] st = (Object[]) em.createNativeQuery("SELECT "
                + "COALESCE((SELECT balance_value FROM admin_wallets WHERE user_id = :id), 0), "
                + "COUNT(*) FILTER (WHERE kind = 'CASHOUT_PAID'), COALESCE(SUM(amount_value) FILTER (WHERE kind = 'CASHOUT_PAID'), 0), "
                + "COALESCE(SUM(amount_value) FILTER (WHERE kind IN ('CASHOUT_COMMISSION', 'CASHIN_COMMISSION')), 0), "
                + "COALESCE(SUM(amount_value) FILTER (WHERE kind = 'WITHDRAWAL'), 0) - COALESCE(SUM(amount_value) FILTER (WHERE kind = 'WITHDRAWAL_REVERSAL'), 0), "
                + "COUNT(*) FILTER (WHERE kind = 'CASHIN'), COALESCE(SUM(amount_value) FILTER (WHERE kind = 'CASHIN'), 0) "
                + "FROM wallet_entries WHERE user_id = :id").setParameter("id", id).getSingleResult();
        m.put("balanceMinor", ((Number) st[0]).longValue());
        m.put("paidCount", ((Number) st[1]).longValue());
        m.put("paidMinor", ((Number) st[2]).longValue());
        m.put("commissionMinor", ((Number) st[3]).longValue());
        m.put("withdrawnMinor", ((Number) st[4]).longValue());
        m.put("cashInCount", ((Number) st[5]).longValue());
        m.put("cashInMinor", ((Number) st[6]).longValue());
        return m;
    }

    @SuppressWarnings("unchecked")
    public Map<String, String> photo(User me, UUID id, String kind) {
        String k = kind == null ? "" : kind.trim().toUpperCase(Locale.ROOT);
        if (!List.of("FRONT", "BACK", "SELFIE").contains(k)) throw new IllegalArgumentException("Unknown photo.");
        List<Object[]> rows = em.createNativeQuery("SELECT content_type, data FROM agent_documents WHERE user_id = :u AND kind = :k")
                .setParameter("u", id).setParameter("k", k).getResultList();
        if (rows.isEmpty()) throw new IllegalArgumentException("That photo was not found.");
        byte[] plain = crypto.decrypt((byte[]) rows.get(0)[1], "agent-doc:" + id + ":" + k);
        audit.record(me, "AGENTS", "AGENT_PHOTO_VIEWED", "Viewed an agent's " + k.toLowerCase(Locale.ROOT) + " photo", id, null, null, null);
        Map<String, String> out = new LinkedHashMap<>();
        out.put("kind", k);
        out.put("contentType", String.valueOf(rows.get(0)[0]));
        out.put("data", Base64.getEncoder().encodeToString(plain));
        return out;
    }

    /** action: APPROVE (pending), REJECT (pending, reason needed), SUSPEND (approved, reason needed), REINSTATE (suspended). Needs the admin PIN. */
    public Map<String, Object> decide(User me, UUID id, String action, String reason, String pin) {
        wallet.verifyPin(me, pin);
        String a = action == null ? "" : action.trim().toUpperCase(Locale.ROOT);
        String why = reason == null ? "" : reason.replaceAll("[\\p{Cntrl}<>]", " ").trim();
        if (why.length() > 300) why = why.substring(0, 300);
        final String from;
        final String to;
        switch (a) {
            case "APPROVE": from = "PENDING"; to = "APPROVED"; break;
            case "REJECT": from = "PENDING"; to = "REJECTED"; break;
            case "SUSPEND": from = "APPROVED"; to = "SUSPENDED"; break;
            case "REINSTATE": from = "SUSPENDED"; to = "APPROVED"; break;
            default: throw new IllegalArgumentException("Unknown action.");
        }
        if ((a.equals("REJECT") || a.equals("SUSPEND")) && why.length() < 3) throw new IllegalArgumentException("Write the reason (the agent will see it).");
        if (a.equals("APPROVE")) {
            Object verified = null;
            try {
                verified = em.createNativeQuery("SELECT email_verified FROM users WHERE id = :id AND role = 'AGENT'").setParameter("id", id).getSingleResult();
            } catch (RuntimeException ignored) {
                // handled below
            }
            if (!Boolean.TRUE.equals(verified)) throw new IllegalArgumentException("This agent has not confirmed their email yet. Approve after they do.");
        }
        final String reasonText = why;
        Integer changed = tx.execute(st -> em.createNativeQuery("UPDATE agent_profiles SET status = :to, reject_reason = :why, reviewed_by = :by, reviewed_at = now() "
                        + "WHERE user_id = :id AND status = :from")
                .setParameter("to", to).setParameter("why", reasonText.isEmpty() || a.equals("APPROVE") || a.equals("REINSTATE") ? null : reasonText)
                .setParameter("by", me.getId()).setParameter("id", id).setParameter("from", from).executeUpdate());
        if (changed == null || changed == 0) throw new IllegalArgumentException("This application is no longer " + from.toLowerCase(Locale.ROOT) + ". Refresh and check.");
        String verb = a.equals("APPROVE") ? "Approved" : a.equals("REJECT") ? "Rejected" : a.equals("SUSPEND") ? "Suspended" : "Reinstated";
        audit.record(me, "AGENTS", "AGENT_" + a, verb + " an agent application", id, null, reasonText.isEmpty() ? null : reasonText, null);
        if (a.equals("APPROVE")) {
            try {
                users.findById(id).ifPresent(mailer::sendAgentApprovedEmail);
            } catch (RuntimeException ignored) {
                // the approval stands even if the email cannot be queued
            }
        }
        return detail(id);
    }
}
