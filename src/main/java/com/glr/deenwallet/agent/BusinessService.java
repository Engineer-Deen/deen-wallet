package com.glr.deenwallet.agent;

import com.glr.deenwallet.notification.AdminAlertService;
import com.glr.deenwallet.user.User;
import com.glr.deenwallet.user.UserRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The Developer account of the Agents app: an approved agent applies to use the DeenWallet API, an admin reviews the application, and only after
 * approval does the business wallet become active. The agent's own ID photos and selfie (already checked when the agent was approved) are the owner
 * identity checks, so they are not uploaded a second time.
 */
@Service
public class BusinessService {

    private static final Logger log = LoggerFactory.getLogger(BusinessService.class);
    private static final java.util.regex.Pattern CTRL = java.util.regex.Pattern.compile("[\\p{Cntrl}<>]");

    /** Change the version when the text changes: partners then sign the new text. */
    public static final String AGREEMENT_VERSION = "1.0";
    public static final String AGREEMENT_TEXT = String.join("\n\n",
            "DeenWallet Transfer API Partner Agreement (version 1.0)",
            "1. Who this is for. This agreement is between you (the Partner) and DeenWallet Transfer. By signing, you confirm that the details you gave in your application are true and that you are the owner of the business or authorised to act for it.",
            "2. What you may do. You may use the DeenWallet API only for lawful business, to collect payments from your own customers. You may not use it for fraud, money laundering, gambling that is not licensed, or anything the law of Sierra Leone forbids.",
            "3. Your keys. Your API keys and webhook secret are private. Never share them or put them in a website or app that others can read. You are responsible for everything done with your keys. If a key may be exposed, tell us at once so it can be replaced.",
            "4. Fees. DeenWallet Transfer charges the fee percentage that we set for your account when we approve it. The fee is taken from each completed deposit before it is added to your business wallet. We tell you in advance if the fee changes.",
            "5. Limits and checks. We set daily and per-payment limits for your account. We may ask for more information about you, your business or a payment at any time. We may hold or refuse a payment, or pause your account, if we suspect fraud or a rule has been broken, or if the law requires it.",
            "6. Refunds and disputes. You are responsible for your own customers, their orders and any refunds. If a customer disputes a payment, you help us look into it and give us the records we ask for.",
            "7. Your business wallet. Money from completed deposits is kept in your DeenWallet business wallet. You may withdraw it to mobile money or a bank account, subject to the limits and fees shown in the app.",
            "8. Ending the agreement. You may stop using the API at any time. We may suspend or close your account if you break this agreement. Money that belongs to you is paid out after we have finished any checks.",
            "9. Privacy. We keep your application, ID and payment records safely and use them only to run the service, to follow the law and to keep the platform safe.",
            "10. Law. This agreement is governed by the laws of Sierra Leone.");

    private static final Set<String> TYPES = Set.of("RETAIL", "ONLINE_STORE", "SERVICES", "EDUCATION", "FINTECH", "NGO", "OTHER");
    private static final Set<String> VOLUMES = Set.of("LT_10K", "10K_100K", "100K_1M", "GT_1M");

    @PersistenceContext
    private EntityManager em;

    private final TransactionTemplate tx;
    private final UserRepository users;
    private final AdminAlertService adminAlerts;

    @Value("${app.support.whatsapp:+23280613600}")
    private String supportWhatsapp;

    @Value("${app.mail.support-email:support@deenwallapp.com}")
    private String supportEmail;

    public BusinessService(TransactionTemplate tx, UserRepository users, AdminAlertService adminAlerts) {
        this.tx = tx;
        this.users = users;
        this.adminAlerts = adminAlerts;
    }

    @SuppressWarnings("unchecked")
    private void requireApprovedAgent(UUID userId) {
        List<Object> st = em.createNativeQuery("SELECT status FROM agent_profiles WHERE user_id = :u").setParameter("u", userId).getResultList();
        if (st.isEmpty() || !"APPROVED".equals(String.valueOf(st.get(0)))) throw new IllegalStateException("Your agent account is not approved.");
    }

    /** Where the Developer account and business wallet stand. Anyone with an agent account may look; only approved agents may apply. */
    @SuppressWarnings("unchecked")
    public Map<String, Object> status(UUID userId) {
        Map<String, Object> m = new LinkedHashMap<>();
        List<Object[]> rows = em.createNativeQuery("SELECT status, business_name, reject_reason, balance_minor, fee_bps, daily_limit_minor, max_balance_minor, account_type, money_blocked "
                + "FROM business_accounts WHERE user_id = :u").setParameter("u", userId).getResultList();
        String status = rows.isEmpty() ? "NONE" : String.valueOf(rows.get(0)[0]);
        m.put("status", status);
        m.put("active", "APPROVED".equals(status));
        m.put("moneyBlocked", !rows.isEmpty() && Boolean.TRUE.equals(rows.get(0)[8]));
        m.put("businessName", rows.isEmpty() ? null : rows.get(0)[1]);
        m.put("rejectReason", rows.isEmpty() ? null : rows.get(0)[2]);
        m.put("balanceMinor", rows.isEmpty() || !"APPROVED".equals(status) ? 0L : ((Number) rows.get(0)[3]).longValue());
        if ("APPROVED".equals(status)) {
            // The same count the deposit check uses: money received today plus payment pages still open. Test mode never counts.
            long limit = ((Number) rows.get(0)[5]).longValue();
            long used = ((Number) em.createNativeQuery("SELECT COALESCE(SUM(amount_minor), 0) FROM business_deposits WHERE user_id = :u AND NOT test "
                    + "AND created_at >= date_trunc('day', now()) AND (status = 'COMPLETED' OR (status = 'PENDING' AND expires_at > now()))")
                    .setParameter("u", userId).getSingleResult()).longValue();
            Map<String, Object> lim = new LinkedHashMap<>();
            lim.put("receiveDailyMinor", limit);
            lim.put("receivedTodayMinor", used);
            lim.put("receiveLeftMinor", Math.max(0L, limit - used));
            long hold = ((Number) rows.get(0)[6]).longValue();
            long bal = ((Number) rows.get(0)[3]).longValue();
            lim.put("holdLimitMinor", hold);                                        // 0 = no limit set
            lim.put("holdLeftMinor", hold > 0 ? Math.max(0L, hold - bal) : 0L);
            lim.put("accountType", String.valueOf(rows.get(0)[7]));
            m.put("limits", lim);
            // Used to ask the agent for business documents (older accounts have none) and to point to a request from an admin.
            m.put("documentCount", ((Number) em.createNativeQuery("SELECT COUNT(*) FROM business_documents WHERE user_id = :u").setParameter("u", userId).getSingleResult()).longValue());
            m.put("detailsRequested", ((Number) em.createNativeQuery("SELECT COUNT(*) FROM limit_requests WHERE user_id = :u AND kind = 'DETAILS' AND status = 'OPEN'")
                    .setParameter("u", userId).getSingleResult()).longValue() > 0);
        }
        if ("NONE".equals(status) || "REJECTED".equals(status)) {
            m.put("agreementVersion", AGREEMENT_VERSION);
            m.put("agreementText", AGREEMENT_TEXT);
        }
        Map<String, String> support = new LinkedHashMap<>();
        support.put("whatsapp", supportWhatsapp);
        support.put("email", supportEmail);
        m.put("support", support);
        return m;
    }

    /** The agent applies for a Developer account. Admins review it. A rejected agent may apply again. */
    public Map<String, Object> apply(UUID userId, String businessName, String businessType, String website, String description, String purpose,
                                     String expectedVolume, String signedName, boolean accepted, String agreementVersion, String ip) {
        requireApprovedAgent(userId);
        User u = users.findById(userId).orElseThrow(() -> new IllegalStateException("Account not found."));

        final String name = clean(businessName);
        final String type = businessType == null ? "" : businessType.trim().toUpperCase(java.util.Locale.ROOT);
        String site = clean(website);
        final String desc = clean(description);
        final String why = clean(purpose);
        final String vol = expectedVolume == null ? "" : expectedVolume.trim().toUpperCase(java.util.Locale.ROOT);
        final String signed = clean(signedName);

        if (name.length() < 2) throw new IllegalArgumentException("Enter your business name.");
        if (name.length() > 150) throw new IllegalArgumentException("The business name is too long.");
        if (!TYPES.contains(type)) throw new IllegalArgumentException("Choose what kind of business this is.");
        if (!site.isEmpty()) {
            if (site.length() > 200 || !site.matches("(?i)^https?://[^\\s]+\\.[^\\s]+$")) {
                throw new IllegalArgumentException("Enter the website like https://example.com, or leave it empty.");
            }
        }
        if (desc.length() < 10) throw new IllegalArgumentException("Tell us a little more about what your business does.");
        if (why.length() < 10) throw new IllegalArgumentException("Tell us a little more about why you need the API.");
        if (desc.length() > 600 || why.length() > 600) throw new IllegalArgumentException("Please keep your answers under 600 characters.");
        if (!VOLUMES.contains(vol)) throw new IllegalArgumentException("Choose how much you expect to collect each month.");
        if (!accepted) throw new IllegalArgumentException("Please accept the partner agreement to continue.");
        if (!AGREEMENT_VERSION.equals(agreementVersion == null ? "" : agreementVersion.trim())) {
            throw new IllegalStateException("The agreement was updated. Please read it again and accept it.");
        }
        String owner = clean(u.getFullName());
        if (!norm(signed).equals(norm(owner))) {
            throw new IllegalArgumentException("Type your full name exactly as it is on your agent account: " + owner);
        }
        final String site2 = site.isEmpty() ? null : site;
        final String ip2 = ip == null ? null : (ip.length() > 64 ? ip.substring(0, 64) : ip);

        String result = tx.execute(st -> {
            List<Object> cur = em.createNativeQuery("SELECT status FROM business_accounts WHERE user_id = :u").setParameter("u", userId).getResultList();
            String s = cur.isEmpty() ? "NONE" : String.valueOf(cur.get(0));
            if ("PENDING".equals(s)) return "Your application is already with us. We will tell you when it is reviewed.";
            if ("APPROVED".equals(s)) return "Your Developer account is already active.";
            if ("SUSPENDED".equals(s)) return "Your Developer account is paused. Please contact support.";
            if ("NONE".equals(s)) {
                em.createNativeQuery("INSERT INTO business_accounts (user_id, business_name, business_type, website, description, purpose, expected_volume, "
                                + "agreement_version, agreement_signed_name, agreement_accepted_at, agreement_ip) "
                                + "VALUES (:u, :n, :t, :w, :d, :p, :v, :av, :sn, now(), :ip)")
                        .setParameter("u", userId).setParameter("n", name).setParameter("t", type).setParameter("w", site2).setParameter("d", desc)
                        .setParameter("p", why).setParameter("v", vol).setParameter("av", AGREEMENT_VERSION).setParameter("sn", signed).setParameter("ip", ip2)
                        .executeUpdate();
            } else {   // REJECTED: the agent may apply again
                em.createNativeQuery("UPDATE business_accounts SET status = 'PENDING', business_name = :n, business_type = :t, website = :w, description = :d, "
                                + "purpose = :p, expected_volume = :v, agreement_version = :av, agreement_signed_name = :sn, agreement_accepted_at = now(), agreement_ip = :ip, "
                                + "reject_reason = NULL, reviewed_by = NULL, reviewed_at = NULL, created_at = now(), updated_at = now() "
                                + "WHERE user_id = :u AND status = 'REJECTED'")
                        .setParameter("u", userId).setParameter("n", name).setParameter("t", type).setParameter("w", site2).setParameter("d", desc)
                        .setParameter("p", why).setParameter("v", vol).setParameter("av", AGREEMENT_VERSION).setParameter("sn", signed).setParameter("ip", ip2)
                        .executeUpdate();
            }
            return null;
        });
        if (result != null) throw new IllegalStateException(result);
        try {
            adminAlerts.notifyAdmins(userId, "agents", "BUSINESS_APPLICATION", "New Developer application",
                    name + " (" + (u.getFullName() == null ? "an agent" : u.getFullName()) + ") applied for a Developer account.");
        } catch (RuntimeException e) {
            log.warn("Could not alert admins about a Developer application: {}", e.toString());
        }
        return status(userId);
    }

    private static String clean(String s) {
        return s == null ? "" : CTRL.matcher(s).replaceAll(" ").trim().replaceAll("\\s+", " ");
    }

    private static String norm(String s) {
        return clean(s).toLowerCase(java.util.Locale.ROOT);
    }
}
