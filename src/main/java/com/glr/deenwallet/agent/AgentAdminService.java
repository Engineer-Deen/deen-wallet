package com.glr.deenwallet.agent;

import com.glr.deenwallet.audit.AuditService;
import com.glr.deenwallet.kyc.KycCrypto;
import com.glr.deenwallet.admin.AdminService;
import com.glr.deenwallet.user.PersonName;
import com.glr.deenwallet.user.User;
import com.glr.deenwallet.user.UserRepository;
import com.glr.deenwallet.userwallet.WalletSweepService;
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
    private final WalletSweepService sweeps;

    public AgentAdminService(TransactionTemplate tx, KycCrypto crypto, AuditService audit, WalletService wallet,
                             AdminService adminService, UserRepository users, WalletMailer mailer, WalletSweepService sweeps) {
        this.sweeps = sweeps;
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
        out.put("waecPending", ((Number) em.createNativeQuery("SELECT COUNT(*) FROM agent_waec_access WHERE status = 'PENDING'").getSingleResult()).longValue());
        out.put("businessPending", ((Number) em.createNativeQuery("SELECT COUNT(*) FROM business_accounts WHERE status = 'PENDING'").getSingleResult()).longValue());
        return out;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> list(String status, String q, int page) {
        String st = status == null ? "ALL" : status.trim().toUpperCase(Locale.ROOT);
        boolean filter = List.of("PENDING", "APPROVED", "REJECTED", "SUSPENDED").contains(st);
        String needle = q == null ? "" : q.trim().toLowerCase(Locale.ROOT);
        boolean search = !needle.isEmpty();
        String like = "%" + needle.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
        StringBuilder sql = new StringBuilder("SELECT CAST(u.id AS text), u.full_name, u.phone, u.email, p.shop_name, p.city, p.status, p.created_at, u.email_verified, u.active, u.locked, "
                + "(SELECT w.status FROM agent_waec_access w WHERE w.user_id = p.user_id), p.agent_code, "
                + "(SELECT b.status FROM business_accounts b WHERE b.user_id = p.user_id) "
                + "FROM agent_profiles p JOIN users u ON u.id = p.user_id WHERE 1 = 1");
        if (filter) sql.append(" AND p.status = :st");
        if ("BUSINESS".equals(st)) sql.append(" AND p.user_id IN (SELECT user_id FROM business_accounts WHERE status = 'PENDING')");
        if ("WAEC".equals(st)) sql.append(" AND p.user_id IN (SELECT user_id FROM agent_waec_access WHERE status = 'PENDING')");
        if (search) sql.append(" AND (lower(u.full_name) LIKE :q ESCAPE '\\' OR u.phone LIKE :q ESCAPE '\\' OR lower(u.email) LIKE :q ESCAPE '\\' OR lower(p.shop_name) LIKE :q ESCAPE '\\' OR upper(p.agent_code) LIKE :q2 ESCAPE '\\')");
        sql.append(" ORDER BY p.created_at DESC LIMIT :lim OFFSET :off");
        jakarta.persistence.Query query = em.createNativeQuery(sql.toString());
        if (filter) query.setParameter("st", st);
        if (search) query.setParameter("q", like).setParameter("q2", like.toUpperCase(Locale.ROOT));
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
            m.put("waecStatus", r[11]);
            m.put("agentCode", r[12]);
            m.put("businessStatus", r[13]);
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
                + "u.full_name, u.phone, u.email, u.email_verified, u.account_number, u.active, u.locked, u.login_failed_attempts, u.login_locked_until, u.pin_attempts, p.agent_code "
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
        m.put("agentCode", r[20]);
        Object[] st = (Object[]) em.createNativeQuery("SELECT "
                + "COALESCE((SELECT balance_value FROM admin_wallets WHERE user_id = :id), 0), "
                + "COUNT(*) FILTER (WHERE kind = 'CASHOUT_PAID'), COALESCE(SUM(amount_value) FILTER (WHERE kind = 'CASHOUT_PAID'), 0), "
                + "COALESCE(SUM(amount_value) FILTER (WHERE kind IN ('CASHOUT_COMMISSION', 'CASHIN_COMMISSION', 'WAEC_COMMISSION', 'ABROAD_COMMISSION')), 0), "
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
        List<Object[]> wa = em.createNativeQuery("SELECT w.status, w.occupation, w.reason, w.reject_reason, w.created_at, w.reviewed_at, rv.full_name "
                + "FROM agent_waec_access w LEFT JOIN users rv ON rv.id = w.reviewed_by WHERE w.user_id = :id").setParameter("id", id).getResultList();
        if (!wa.isEmpty()) {
            Object[] w = wa.get(0);
            Map<String, Object> wm = new LinkedHashMap<>();
            wm.put("status", w[0]);
            wm.put("occupation", w[1]);
            wm.put("reason", w[2]);
            wm.put("rejectReason", w[3]);
            wm.put("requestedAt", iso(w[4]));
            wm.put("reviewedAt", iso(w[5]));
            wm.put("reviewedBy", w[6]);
            Object[] sales = (Object[]) em.createNativeQuery("SELECT COUNT(*), COALESCE(SUM(quantity), 0), COALESCE(SUM(commission_minor), 0) FROM agent_waec_sales WHERE agent_id = :id")
                    .setParameter("id", id).getSingleResult();
            wm.put("sales", ((Number) sales[0]).longValue());
            wm.put("pins", ((Number) sales[1]).longValue());
            wm.put("commissionMinor", ((Number) sales[2]).longValue());
            m.put("waec", wm);
        }
        List<Object[]> bz = em.createNativeQuery("SELECT b.status, b.business_name, b.business_type, b.website, b.description, b.purpose, b.expected_volume, "
                + "b.agreement_version, b.agreement_signed_name, b.agreement_accepted_at, b.reject_reason, b.reviewed_at, rv.full_name, b.fee_bps, b.daily_limit_minor, "
                + "b.balance_minor, b.created_at, b.customer_fee_bps, b.withdraw_fee_bps, b.payout_reserve_minor, b.card_fee_bps, b.max_balance_minor, b.account_type, b.money_blocked, b.block_reason, b.blocked_at, "
                + "COALESCE((SELECT SUM(s.amount_minor) FROM business_seizures s WHERE s.user_id = b.user_id), 0) FROM business_accounts b LEFT JOIN users rv ON rv.id = b.reviewed_by WHERE b.user_id = :id").setParameter("id", id).getResultList();
        if (!bz.isEmpty()) {
            Object[] b = bz.get(0);
            Map<String, Object> bm = new LinkedHashMap<>();
            bm.put("status", b[0]);
            bm.put("businessName", b[1]);
            bm.put("businessType", b[2]);
            bm.put("website", b[3]);
            bm.put("description", b[4]);
            bm.put("purpose", b[5]);
            bm.put("expectedVolume", b[6]);
            bm.put("agreementVersion", b[7]);
            bm.put("signedName", b[8]);
            bm.put("acceptedAt", iso(b[9]));
            bm.put("rejectReason", b[10]);
            bm.put("reviewedAt", iso(b[11]));
            bm.put("reviewedBy", b[12]);
            bm.put("feeBps", ((Number) b[13]).intValue());
            bm.put("dailyLimitMinor", ((Number) b[14]).longValue());
            bm.put("balanceMinor", ((Number) b[15]).longValue());
            bm.put("requestedAt", iso(b[16]));
            bm.put("customerFeeBps", ((Number) b[17]).intValue());
            bm.put("withdrawFeeBps", ((Number) b[18]).intValue());
            bm.put("reserveMinor", ((Number) b[19]).longValue());
            bm.put("cardFeeBps", ((Number) b[20]).intValue());
            bm.put("holdLimitMinor", ((Number) b[21]).longValue());
            bm.put("accountType", String.valueOf(b[22]));
            bm.put("moneyBlocked", Boolean.TRUE.equals(b[23]));
            bm.put("blockReason", b[24]);
            bm.put("blockedAt", iso(b[25]));
            bm.put("takenMinor", ((Number) b[26]).longValue());
            bm.put("documents", BusinessDocumentService.meta(em.createNativeQuery("SELECT id, name, content_type, size_bytes, created_at FROM business_documents WHERE user_id = :u ORDER BY created_at, name")
                    .setParameter("u", id).getResultList()));
            m.put("business", bm);
        }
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

    /** One business paper of an agent, decrypted. Every time an admin opens or downloads one it is recorded in the audit log. */
    @SuppressWarnings("unchecked")
    public Map<String, String> businessDocument(User me, UUID id, UUID docId) {
        List<Object[]> rows = em.createNativeQuery("SELECT name, content_type, data FROM business_documents WHERE id = :d AND user_id = :u")
                .setParameter("d", docId).setParameter("u", id).getResultList();
        if (rows.isEmpty()) throw new IllegalArgumentException("That file was not found.");
        byte[] plain = crypto.decrypt((byte[]) rows.get(0)[2], "business-doc:" + id + ":" + docId);
        audit.record(me, "AGENTS", "BUSINESS_DOC_VIEWED", "Opened a business document of an agent", id, null, null, null);
        Map<String, String> out = new LinkedHashMap<>();
        out.put("name", String.valueOf(rows.get(0)[0]));
        out.put("contentType", String.valueOf(rows.get(0)[1]));
        out.put("data", Base64.getEncoder().encodeToString(plain));
        return out;
    }

    /**
     * The Developer account (business API) of an agent. action: APPROVE (waiting; sets the deposit fee percentage and the daily limit), REJECT (waiting, reason
     * needed), UPDATE (approved: change the fee and limit), SUSPEND (approved, reason needed), REINSTATE (suspended). Needs the admin PIN.
     */
    public Map<String, Object> businessDecide(User me, UUID id, String action, String reason, String pin,
                                              java.math.BigDecimal feePercent, java.math.BigDecimal dailyLimit,
                                              java.math.BigDecimal customerFeePercent, java.math.BigDecimal withdrawFeePercent, java.math.BigDecimal cardFeePercent) {
        wallet.verifyPin(me, pin);
        agentUser(id);
        String a = action == null ? "" : action.trim().toUpperCase(Locale.ROOT);
        String why = reason == null ? "" : reason.replaceAll("[\\p{Cntrl}<>]", " ").trim();
        if (why.length() > 300) why = why.substring(0, 300);
        final String from;
        final String to;
        switch (a) {
            case "APPROVE": from = "PENDING"; to = "APPROVED"; break;
            case "REJECT": from = "PENDING"; to = "REJECTED"; break;
            case "UPDATE": from = "APPROVED"; to = "APPROVED"; break;
            case "SUSPEND": from = "APPROVED"; to = "SUSPENDED"; break;
            case "REINSTATE": from = "SUSPENDED"; to = "APPROVED"; break;
            default: throw new IllegalArgumentException("Unknown action.");
        }
        if ((a.equals("REJECT") || a.equals("SUSPEND")) && why.length() < 3) throw new IllegalArgumentException("Write the reason (the agent will see it).");
        final boolean terms = a.equals("APPROVE") || a.equals("UPDATE");
        int feeBps = 0;
        int customerBps = 0;
        int withdrawBps = 0;
        int cardBps = 250;
        long limitMinor = 0L;
        if (terms) {
            if (feePercent == null || dailyLimit == null || customerFeePercent == null || withdrawFeePercent == null || cardFeePercent == null) throw new IllegalArgumentException("Fill in the three fees and the daily limit.");
            java.math.BigDecimal payout = com.glr.deenwallet.settings.PlatformSettings.get(com.glr.deenwallet.settings.PlatformSettings.WALLET_PAYOUT);
            String payoutText = payout.stripTrailingZeros().toPlainString() + "%";
            if (customerFeePercent.signum() < 0 || customerFeePercent.compareTo(java.math.BigDecimal.TEN) > 0) throw new IllegalArgumentException("What the customer pays on top must be between 0% and 10%.");
            if (feePercent.signum() < 0 || feePercent.compareTo(java.math.BigDecimal.TEN) > 0) throw new IllegalArgumentException("What the business pays on a deposit must be between 0% and 10%.");
            if (withdrawFeePercent.signum() < 0 || withdrawFeePercent.compareTo(payout) > 0) throw new IllegalArgumentException("What the business pays on a withdrawal cannot be more than the payout fee of " + payoutText + ".");
            if (customerFeePercent.add(withdrawFeePercent).compareTo(payout) < 0) {
                throw new IllegalArgumentException("The customer fee plus what the business pays on a withdrawal must be at least " + payoutText + ", so the provider's payout charge is covered.");
            }
            java.math.BigDecimal providerCard = new java.math.BigDecimal(com.glr.deenwallet.agent.BusinessDepositService.CARD_PROVIDER_BPS + com.glr.deenwallet.agent.BusinessDepositService.CARD_OWN_BPS).movePointLeft(2);
            if (cardFeePercent.compareTo(providerCard) < 0 || cardFeePercent.compareTo(java.math.BigDecimal.TEN) > 0) {
                throw new IllegalArgumentException("What the customer pays on a card must be between " + providerCard.stripTrailingZeros().toPlainString() + "% (the card provider's 1% plus DeenWallet's 1.5%) and 10%.");
            }
            if (dailyLimit.signum() <= 0 || dailyLimit.compareTo(new java.math.BigDecimal("10000000")) > 0) {
                throw new IllegalArgumentException("The daily limit must be between SLE 1 and SLE 10,000,000.");
            }
            feeBps = feePercent.movePointRight(2).setScale(0, java.math.RoundingMode.HALF_UP).intValueExact();
            customerBps = customerFeePercent.movePointRight(2).setScale(0, java.math.RoundingMode.HALF_UP).intValueExact();
            cardBps = cardFeePercent.movePointRight(2).setScale(0, java.math.RoundingMode.HALF_UP).intValueExact();
            withdrawBps = withdrawFeePercent.movePointRight(2).setScale(0, java.math.RoundingMode.HALF_UP).intValueExact();
            limitMinor = dailyLimit.movePointRight(2).setScale(0, java.math.RoundingMode.HALF_UP).longValueExact();
        }
        final String reasonText = why;
        final int fee = feeBps;
        final int customerFee = customerBps;
        final int withdrawFee = withdrawBps;
        final int cardFee = cardBps;
        final long limit = limitMinor;
        Integer changed = tx.execute(st -> {
            if (terms) {
                return em.createNativeQuery("UPDATE business_accounts SET status = :to, fee_bps = :fee, customer_fee_bps = :cfee, withdraw_fee_bps = :wfee, card_fee_bps = :kfee, daily_limit_minor = :lim, reject_reason = NULL, reviewed_by = :by, "
                                + "reviewed_at = now(), updated_at = now() WHERE user_id = :id AND status = :from")
                        .setParameter("to", to).setParameter("fee", fee).setParameter("cfee", customerFee).setParameter("wfee", withdrawFee).setParameter("kfee", cardFee).setParameter("lim", limit).setParameter("by", me.getId())
                        .setParameter("id", id).setParameter("from", from).executeUpdate();
            }
            return em.createNativeQuery("UPDATE business_accounts SET status = :to, reject_reason = :why, reviewed_by = :by, reviewed_at = now(), updated_at = now() "
                            + "WHERE user_id = :id AND status = :from")
                    .setParameter("to", to).setParameter("why", reasonText.isEmpty() || a.equals("REINSTATE") ? null : reasonText)
                    .setParameter("by", me.getId()).setParameter("id", id).setParameter("from", from).executeUpdate();
        });
        if (changed == null || changed == 0) throw new IllegalArgumentException("This application is no longer " + from.toLowerCase(Locale.ROOT) + ". Refresh and check.");
        String verb = a.equals("APPROVE") ? "Approved" : a.equals("REJECT") ? "Rejected" : a.equals("UPDATE") ? "Changed the fee and limit of" : a.equals("SUSPEND") ? "Suspended" : "Reinstated";
        String detail = terms ? " (customer pays " + new java.math.BigDecimal(customerFee).movePointLeft(2).toPlainString() + "%, business pays " + new java.math.BigDecimal(fee).movePointLeft(2).toPlainString() + "% on deposit and " + new java.math.BigDecimal(withdrawFee).movePointLeft(2).toPlainString() + "% on withdrawal, daily limit SLE " + new java.math.BigDecimal(limit).movePointLeft(2).toPlainString() + ")" : "";
        audit.record(me, "AGENTS", "AGENT_BUSINESS_" + a, verb + " a Developer account" + detail, id, null, reasonText.isEmpty() ? null : reasonText, null);
        try {
            if (a.equals("APPROVE") || a.equals("REINSTATE")) {
                wallet.notifyAgent(id, "Your Developer account is active", "Your application was approved. Your business wallet is now active in the DeenWallet Agents app.", new String[0][]);
            } else if (a.equals("REJECT") || a.equals("SUSPEND")) {
                wallet.notifyAgent(id, a.equals("REJECT") ? "Developer application not approved" : "Developer account paused", "Reason: " + reasonText, new String[0][]);
            }
        } catch (RuntimeException ignored) {
            // the decision stands even if the email cannot be queued
        }
        return detail(id);
    }

    /** The account type (BUSINESS, STUDENT or OTHER) of an agent's business account, and the most its wallet may hold, in SLE (0 = no limit). Only stops NEW payments from coming in; it never touches money already there. Needs the admin PIN. */
    public Map<String, Object> businessHoldLimit(User me, UUID id, String accountType, java.math.BigDecimal limit, String pin) {
        wallet.verifyPin(me, pin);
        agentUser(id);
        final String type = accountType == null ? "" : accountType.trim().toUpperCase(java.util.Locale.ROOT);
        if (!type.equals("BUSINESS") && !type.equals("STUDENT") && !type.equals("OTHER")) throw new IllegalArgumentException("Choose the account type.");
        if (limit == null || limit.signum() < 0 || limit.compareTo(new java.math.BigDecimal("100000000")) > 0) {
            throw new IllegalArgumentException("Enter the wallet limit in SLE, from 0 (no limit) up to 100,000,000.");
        }
        final long minor;
        try {
            minor = limit.movePointRight(2).setScale(0, java.math.RoundingMode.UNNECESSARY).longValueExact();
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException("Use at most 2 decimal places.");
        }
        Integer changed = tx.execute(st -> em.createNativeQuery("UPDATE business_accounts SET account_type = :t, max_balance_minor = :m, updated_at = now() WHERE user_id = :id AND status IN ('APPROVED', 'SUSPENDED')")
                .setParameter("t", type).setParameter("m", minor).setParameter("id", id).executeUpdate());
        if (changed == null || changed == 0) throw new IllegalArgumentException("This agent has no active Developer account.");
        audit.record(me, "AGENTS", "AGENT_BUSINESS_HOLDLIMIT", minor == 0 ? "Removed the business wallet limit of an agent" : "Set the business wallet limit of an agent to SLE " + limit.setScale(2, java.math.RoundingMode.UNNECESSARY).toPlainString(), id, null, null, null);
        return detail(id);
    }

    /**
     * Stops a business from taking new deposits and from withdrawing (BLOCK) or lets it again (UNBLOCK). The account stays open and the owner can still sign in.
     * Money already in the wallet is not touched. A reason is needed to block. Needs the admin PIN.
     */
    public Map<String, Object> businessMoneyBlock(User me, UUID id, String action, String reason, String pin) {
        wallet.verifyPin(me, pin);
        agentUser(id);
        final String a = action == null ? "" : action.trim().toUpperCase(Locale.ROOT);
        if (!a.equals("BLOCK") && !a.equals("UNBLOCK")) throw new IllegalArgumentException("Unknown action.");
        String why = reason == null ? "" : reason.replaceAll("[\\p{Cntrl}<>]", " ").trim();
        if (why.length() > 300) why = why.substring(0, 300);
        if (a.equals("BLOCK") && why.length() < 3) throw new IllegalArgumentException("Write the reason (it is saved in the audit log).");
        final boolean block = a.equals("BLOCK");
        final String reasonText = why;
        Integer changed = tx.execute(st -> em.createNativeQuery("UPDATE business_accounts SET money_blocked = :b, block_reason = :r, blocked_at = CASE WHEN :b THEN now() ELSE NULL END, "
                        + "blocked_by = CASE WHEN :b THEN CAST(:by AS uuid) ELSE NULL END, updated_at = now() WHERE user_id = :id AND status IN ('APPROVED', 'SUSPENDED') AND money_blocked = :was")
                .setParameter("b", block).setParameter("r", block ? reasonText : null).setParameter("by", me.getId().toString()).setParameter("id", id).setParameter("was", !block).executeUpdate());
        if (changed == null || changed == 0) throw new IllegalArgumentException(block ? "This business is already blocked, or has no active Developer account." : "This business is not blocked.");
        audit.record(me, "AGENTS", block ? "AGENT_BUSINESS_MONEY_BLOCK" : "AGENT_BUSINESS_MONEY_UNBLOCK", block ? "Blocked deposits and withdrawals of a business" : "Unblocked deposits and withdrawals of a business",
                id, null, block ? reasonText : null, null);
        try {
            if (block) {
                wallet.notifyAgentInApp(id, "Deposits and withdrawals are paused", "Deposits and withdrawals of your business wallet are paused while DeenWallet reviews your account. Your account stays open. Please contact DeenWallet support.", new String[0][]);
            } else {
                wallet.notifyAgent(id, "Deposits and withdrawals are back", "The review is finished. Deposits and withdrawals of your business wallet work again.", new String[0][]);
            }
        } catch (RuntimeException ignored) {
            // the decision stands even if the notice cannot be queued
        }
        return detail(id);
    }

    /**
     * Takes an amount out of a BLOCKED business wallet and moves it to the DeenWallet main account (for example to return to a victim after an investigation).
     * Only while blocked, never more than the wallet holds, reason needed (the owner is emailed with it), admin PIN needed. Written in the wallet history and the audit log.
     */
    public Map<String, Object> businessTakeFunds(User me, UUID id, java.math.BigDecimal amount, String reason, String pin) {
        wallet.verifyPin(me, pin);
        agentUser(id);
        String why = reason == null ? "" : reason.replaceAll("[\\p{Cntrl}<>]", " ").trim();
        if (why.length() > 300) why = why.substring(0, 300);
        if (why.length() < 10) throw new IllegalArgumentException("Write the reason in full (at least 10 letters). The business owner will read it in the email.");
        if (amount == null || amount.signum() <= 0 || amount.compareTo(new java.math.BigDecimal("100000000")) > 0) throw new IllegalArgumentException("Enter the amount in SLE.");
        final long minor;
        try {
            minor = amount.movePointRight(2).setScale(0, java.math.RoundingMode.UNNECESSARY).longValueExact();
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException("Use at most 2 decimal places.");
        }
        final String reasonText = why;
        final UUID seizureId = UUID.randomUUID();
        final String ref = "HLD-" + seizureId.toString().substring(0, 8).toUpperCase(Locale.ROOT);
        final long[] left = new long[1];
        tx.executeWithoutResult(st -> {
            @SuppressWarnings("unchecked")
            List<Object[]> rows = em.createNativeQuery("SELECT money_blocked, balance_minor FROM business_accounts WHERE user_id = :u AND status IN ('APPROVED', 'SUSPENDED') FOR UPDATE")
                    .setParameter("u", id).getResultList();
            if (rows.isEmpty()) throw new IllegalArgumentException("This agent has no active Developer account.");
            if (!Boolean.TRUE.equals(rows.get(0)[0])) throw new IllegalArgumentException("Block deposits and withdrawals first. Funds can only be taken while the business is blocked.");
            long balance = ((Number) rows.get(0)[1]).longValue();
            if (minor > balance) throw new IllegalArgumentException("The business wallet holds SLE " + new java.math.BigDecimal(balance).movePointLeft(2).toPlainString() + ", which is less than the amount.");
            em.createNativeQuery("UPDATE business_accounts SET balance_minor = balance_minor - :a, updated_at = now() WHERE user_id = :u").setParameter("a", minor).setParameter("u", id).executeUpdate();
            left[0] = balance - minor;
            em.createNativeQuery("INSERT INTO business_wallet_entries (id, user_id, kind, amount_minor, fee_minor, balance_after, note) VALUES (:id, :u, 'SEIZURE', :a, 0, :b, :n)")
                    .setParameter("id", UUID.randomUUID()).setParameter("u", id).setParameter("a", -minor).setParameter("b", left[0])
                    .setParameter("n", ("Taken by DeenWallet " + ref + ": " + reasonText).substring(0, Math.min(200, ("Taken by DeenWallet " + ref + ": " + reasonText).length()))).executeUpdate();
            em.createNativeQuery("INSERT INTO business_seizures (id, user_id, amount_minor, reason, reference, admin_id) VALUES (:id, :u, :a, :r, :ref, :by)")
                    .setParameter("id", seizureId).setParameter("u", id).setParameter("a", minor).setParameter("r", reasonText).setParameter("ref", ref).setParameter("by", me.getId()).executeUpdate();
            sweeps.accrueFrom("bzhold-" + seizureId, WalletSweepService.FROM_WALLET, WalletSweepService.MAIN, minor, "Taken from a business wallet " + ref);
        });
        String shown = "SLE " + amount.setScale(2, java.math.RoundingMode.UNNECESSARY).toPlainString();
        audit.record(me, "AGENTS", "AGENT_BUSINESS_TAKE_FUNDS", "Took " + shown + " from a business wallet (" + ref + ")", id, null, reasonText, null);
        try {
            wallet.notifyAgent(id, "Funds were taken from your business wallet", "DeenWallet took money from your business wallet after a complaint was reviewed. Reason: " + reasonText, new String[][] {
                    {"Amount taken", shown}, {"Reference", ref}, {"Wallet balance now", "SLE " + new java.math.BigDecimal(left[0]).movePointLeft(2).setScale(2).toPlainString()}});
        } catch (RuntimeException ignored) {
            // the money move stands even if the email cannot be queued
        }
        return detail(id);
    }

    /** WAEC selling for an agent. action: APPROVE or REJECT (a waiting request; REJECT needs a reason), SUSPEND (approved, reason needed), REINSTATE. Needs the admin PIN. */
    public Map<String, Object> waecDecide(User me, UUID id, String action, String reason, String pin) {
        wallet.verifyPin(me, pin);
        agentUser(id);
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
        final String reasonText = why;
        Integer changed = tx.execute(st -> em.createNativeQuery("UPDATE agent_waec_access SET status = :to, reject_reason = :why, reviewed_by = :by, reviewed_at = now(), updated_at = now() "
                        + "WHERE user_id = :id AND status = :from")
                .setParameter("to", to).setParameter("why", reasonText.isEmpty() || a.equals("APPROVE") || a.equals("REINSTATE") ? null : reasonText)
                .setParameter("by", me.getId()).setParameter("id", id).setParameter("from", from).executeUpdate());
        if (changed == null || changed == 0) throw new IllegalArgumentException("This request is no longer " + from.toLowerCase(Locale.ROOT) + ". Refresh and check.");
        String verb = a.equals("APPROVE") ? "Approved" : a.equals("REJECT") ? "Rejected" : a.equals("SUSPEND") ? "Suspended" : "Reinstated";
        audit.record(me, "AGENTS", "AGENT_WAEC_" + a, verb + " an agent for WAEC pin selling", id, null, reasonText.isEmpty() ? null : reasonText, null);
        try {
            if (a.equals("APPROVE") || a.equals("REINSTATE")) {
                wallet.notifyAgent(id, "You can sell WAEC pins", "Your request was approved. Open the WAEC service in your DeenWallet Agents app to start selling.", new String[0][]);
            } else {
                wallet.notifyAgent(id, a.equals("REJECT") ? "WAEC request not approved" : "WAEC selling paused", "Reason: " + reasonText, new String[0][]);
            }
        } catch (RuntimeException ignored) {
            // the decision stands even if the email cannot be queued
        }
        return detail(id);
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
