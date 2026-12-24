package com.glr.deenwallet.agent;

import com.glr.deenwallet.notification.AdminAlertService;
import com.glr.deenwallet.settings.PlatformSettings;
import com.glr.deenwallet.transaction.Transaction;
import com.glr.deenwallet.transaction.TransactionRepository;
import com.glr.deenwallet.transaction.TransactionService;
import com.glr.deenwallet.transaction.TransactionServiceType;
import com.glr.deenwallet.transaction.TransactionStatus;
import com.glr.deenwallet.user.User;
import com.glr.deenwallet.user.UserRepository;
import com.glr.deenwallet.userwallet.WalletSweepService;
import com.glr.deenwallet.waec.WaecFulfillmentService;
import com.glr.deenwallet.waec.WaecPinService;
import com.glr.deenwallet.waec.WaecPricing;
import com.glr.deenwallet.wallet.WalletService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Agents selling WAEC result pins. An approved agent first asks for access (what they do, why); an admin approves. After that the agent sells pins at the
 * agent price (set in Admin, Fees and limits, WAEC pins). Of that price, the normal pin price goes to DeenWallet and the rest is the agent's commission.
 * The sale takes the agent price from the agent's wallet and gives the commission straight back, so the pins cost the agent the normal pin price.
 * Pins are emailed to the receiver. Reserve pins, take the money, sell the pins and write the sale all happen in ONE database transaction: either everything
 * happens or nothing does.
 */
@Service
public class AgentWaecService {

    private static final Logger log = LoggerFactory.getLogger(AgentWaecService.class);
    private static final java.util.regex.Pattern CTRL = java.util.regex.Pattern.compile("[\\p{Cntrl}<>]");

    @PersistenceContext
    private EntityManager em;

    private final TransactionTemplate tx;
    private final UserRepository users;
    private final WalletService walletService;
    private final TransactionService transactionService;
    private final TransactionRepository transactions;
    private final WaecPinService pinService;
    private final WaecFulfillmentService fulfillment;
    private final WaecPricing pricing;
    private final AdminAlertService adminAlerts;
    private final WalletSweepService sweeps;

    public AgentWaecService(TransactionTemplate tx, UserRepository users, WalletService walletService, TransactionService transactionService,
                            TransactionRepository transactions, WaecPinService pinService, WaecFulfillmentService fulfillment, WaecPricing pricing,
                            AdminAlertService adminAlerts, WalletSweepService sweeps) {
        this.tx = tx;
        this.users = users;
        this.walletService = walletService;
        this.transactionService = transactionService;
        this.transactions = transactions;
        this.pinService = pinService;
        this.fulfillment = fulfillment;
        this.pricing = pricing;
        this.adminAlerts = adminAlerts;
        this.sweeps = sweeps;
    }

    // Prices (all in minor units)
    private static long agentPriceMinor() { return PlatformSettings.minor(PlatformSettings.WAEC_AGENT_PRICE); }

    private static long costMinor() { return PlatformSettings.minor(PlatformSettings.WAEC_PRICE); }

    private static long commissionMinor() { return Math.max(0L, agentPriceMinor() - costMinor()); }

    private static int maxQuantity() { return PlatformSettings.get(PlatformSettings.WAEC_AGENT_MAX).intValueExact(); }

    // Access
    @SuppressWarnings("unchecked")
    private void requireApprovedAgent(UUID userId) {
        List<Object> st = em.createNativeQuery("SELECT status FROM agent_profiles WHERE user_id = :u").setParameter("u", userId).getResultList();
        if (st.isEmpty() || !"APPROVED".equals(String.valueOf(st.get(0)))) throw new IllegalStateException("Your agent account is not approved.");
    }

    @SuppressWarnings("unchecked")
    private String access(UUID userId) {
        List<Object> st = em.createNativeQuery("SELECT status FROM agent_waec_access WHERE user_id = :u").setParameter("u", userId).getResultList();
        return st.isEmpty() ? "NONE" : String.valueOf(st.get(0));
    }

    private void requireWaecAccess(UUID userId) {
        requireApprovedAgent(userId);
        String a = access(userId);
        if (!"APPROVED".equals(a)) throw new IllegalStateException("You are not approved to sell WAEC pins yet.");
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> status(UUID userId) {
        requireApprovedAgent(userId);
        Map<String, Object> m = new LinkedHashMap<>();
        List<Object[]> rows = em.createNativeQuery("SELECT status, occupation, reason, reject_reason FROM agent_waec_access WHERE user_id = :u").setParameter("u", userId).getResultList();
        m.put("access", rows.isEmpty() ? "NONE" : String.valueOf(rows.get(0)[0]));
        m.put("occupation", rows.isEmpty() ? null : rows.get(0)[1]);
        m.put("rejectReason", rows.isEmpty() ? null : rows.get(0)[3]);
        long available = pinService.isOperational() ? pinService.availableCount() : 0L;
        m.put("priceMinor", agentPriceMinor());
        m.put("commissionMinor", commissionMinor());
        m.put("costMinor", costMinor());
        m.put("maxQuantity", (int) Math.max(0, Math.min(maxQuantity(), available)));
        m.put("inStock", available > 0);
        m.put("phoneDeliveryAvailable", false);   // by phone number: coming soon
        return m;
    }

    /** The agent asks to sell WAEC pins. Admins see it under Agents, WAEC requests. */
    public Map<String, Object> request(UUID userId, String occupation, String reason) {
        requireApprovedAgent(userId);
        String occ = clean(occupation);
        String why = clean(reason);
        if (occ.length() < 3) throw new IllegalArgumentException("Tell us what you do (for example: school owner, or I help students apply).");
        if (why.length() < 10) throw new IllegalArgumentException("Tell us a little more about why you want to sell WAEC pins.");
        if (occ.length() > 200) occ = occ.substring(0, 200);
        if (why.length() > 600) why = why.substring(0, 600);
        final String o = occ, w = why;
        String result = tx.execute(st -> {
            String cur = access(userId);
            if ("PENDING".equals(cur)) return "Your request is already with us. We will tell you when it is approved.";
            if ("APPROVED".equals(cur)) return "You are already approved to sell WAEC pins.";
            if ("SUSPENDED".equals(cur)) return "Your WAEC selling is paused. Please contact support.";
            if ("NONE".equals(cur)) {
                em.createNativeQuery("INSERT INTO agent_waec_access (user_id, occupation, reason) VALUES (:u, :o, :w)")
                        .setParameter("u", userId).setParameter("o", o).setParameter("w", w).executeUpdate();
            } else {   // REJECTED: the agent may ask again
                em.createNativeQuery("UPDATE agent_waec_access SET status = 'PENDING', occupation = :o, reason = :w, reject_reason = NULL, reviewed_by = NULL, reviewed_at = NULL, "
                        + "created_at = now(), updated_at = now() WHERE user_id = :u AND status = 'REJECTED'")
                        .setParameter("u", userId).setParameter("o", o).setParameter("w", w).executeUpdate();
            }
            return null;
        });
        if (result != null) throw new IllegalStateException(result);
        try {
            User u = users.findById(userId).orElse(null);
            adminAlerts.notifyAdmins(userId, "agents", "AGENT_WAEC_REQUEST", "New WAEC request",
                    (u == null ? "An agent" : u.getFullName()) + " asked to sell WAEC pins. Open Agents, then WAEC requests, to review it.");
        } catch (RuntimeException e) {
            log.warn("Could not alert admins about a WAEC request: {}", e.toString());
        }
        return status(userId);
    }

    public Map<String, Object> quote(UUID userId, int quantity) {
        requireWaecAccess(userId);
        int q = requireQuantity(quantity);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("quantity", q);
        m.put("unitPriceMinor", agentPriceMinor());
        m.put("totalMinor", Math.multiplyExact(agentPriceMinor(), (long) q));
        m.put("commissionMinor", Math.multiplyExact(commissionMinor(), (long) q));
        m.put("costMinor", Math.multiplyExact(costMinor(), (long) q));
        return m;
    }

    private int requireQuantity(int quantity) {
        if (quantity < 1) throw new IllegalArgumentException("Choose how many pins you are selling.");
        if (quantity > maxQuantity()) throw new IllegalArgumentException("You can sell at most " + maxQuantity() + " pins at a time.");
        return quantity;
    }

    // The sale
    public Map<String, Object> sell(UUID userId, int quantity, String emailRaw, String pin, String requestId) {
        requireWaecAccess(userId);
        User agent = users.findById(userId).orElseThrow(() -> new IllegalArgumentException("Agent account not found."));
        if (!"AGENT".equals(agent.getRole()) || !agent.isActive()) throw new IllegalStateException("Your agent account is not available.");
        if (agent.getPinHash() == null || agent.getPinHash().isEmpty()) throw new IllegalArgumentException("Create your PIN first.");
        walletService.verifyPin(agent, pin);
        final int q = requireQuantity(quantity);
        final String rid = requestId == null ? "" : requestId.trim();
        if (!rid.matches("[A-Za-z0-9-]{8,64}")) throw new IllegalArgumentException("Please close this window and try again.");
        final String email = pricing.resolveDeliveryEmail(emailRaw, null);   // the receiver's email is required: there is no "registered email" to fall back on
        if (!pinService.isOperational()) throw new IllegalStateException("WAEC pin sales are temporarily unavailable. Please try again later.");
        if (pinService.availableCount() < q) throw new IllegalStateException("Not enough WAEC pins in stock right now. Please try again later.");
        final long unit = agentPriceMinor();
        final long gross = Math.multiplyExact(unit, (long) q);
        final long commission = Math.multiplyExact(commissionMinor(), (long) q);

        Map<String, Object> out = tx.execute(st -> {
            int inserted = em.createNativeQuery("INSERT INTO agent_waec_sales (id, agent_id, request_id, quantity, unit_price_minor, gross_minor, commission_minor, delivery_email) "
                            + "VALUES (:id, :a, :r, :q, :u, :g, :c, :e) ON CONFLICT (agent_id, request_id) DO NOTHING")
                    .setParameter("id", UUID.randomUUID()).setParameter("a", userId).setParameter("r", rid).setParameter("q", q).setParameter("u", unit)
                    .setParameter("g", gross).setParameter("c", commission).setParameter("e", email).executeUpdate();
            if (inserted == 0) return sameSale(userId, rid);   // the same tap sent twice: show the first result, sell nothing more

            Transaction t = transactions.save(Transaction.builder()
                    .userId(userId)
                    .amountCurrency("SLE")
                    .amountValue(gross)
                    .feeValue(0L)
                    .monimeDepositFeeValue(0L)
                    .deenWalletFeeValue(0L)
                    .monimeWithdrawalFeeValue(0L)
                    .totalChargedValue(gross)
                    .sourceProviderId("agent")
                    .sourcePhone("AGENT")
                    .serviceType(TransactionServiceType.WAEC_RESULT_PIN)
                    .destinationBankKycVerified(false)
                    .status(TransactionStatus.AWAITING_PAYMENT)
                    .smsSent(false)
                    .transactionCode(transactionService.generateTransactionCode())
                    .monimePaymentCodeId("agent-" + UUID.randomUUID())
                    .build());
            pinService.reserveForTransaction(t, q, email, new WaecPricing.Quote(q, unit, gross, 0L, gross));
            walletService.debitAgentForWaec(userId, gross, commission, "WAEC pins x" + q + " to " + mask(email));
            // Every WAEC payment belongs in the WAEC account: the system's share (agent price minus the agent's commission) leaves the agents account for it.
            sweeps.accrueFrom("agw-" + t.getTransactionCode(), WalletSweepService.FROM_AGENT, WalletSweepService.WAEC, gross - commission, "Agent WAEC pins " + t.getTransactionCode());
            if (fulfillment.fulfill(t) != WaecFulfillmentService.Outcome.FULFILLED) {
                throw new IllegalStateException("The WAEC service is temporarily unavailable. Please try again later.");
            }
            t.setStatus(TransactionStatus.COMPLETED);
            transactions.save(t);
            em.createNativeQuery("UPDATE agent_waec_sales SET transaction_id = :t, transaction_code = :c WHERE agent_id = :a AND request_id = :r")
                    .setParameter("t", t.getId()).setParameter("c", t.getTransactionCode()).setParameter("a", userId).setParameter("r", rid).executeUpdate();
            Map<String, Object> m = result(t.getTransactionCode(), q, gross, commission, email);
            m.put("fresh", true);
            return m;
        });
        if (out != null && Boolean.TRUE.equals(out.remove("fresh"))) {
            log.info("Agent {} sold {} WAEC pin(s) for {} minor, commission {} ({})", agent.getEmail(), q, gross, commission, out.get("transactionCode"));
            try {
                walletService.notifyAgent(userId, "WAEC pins sold", "The pins were emailed to the receiver.", new String[][] {
                        {"Reference", String.valueOf(out.get("transactionCode"))}, {"Pins", String.valueOf(q)}, {"Sent to", mask(email)},
                        {"Collected from the customer", sle(gross)}, {"Your commission", sle(commission)}});
            } catch (RuntimeException e) {
                log.warn("Could not queue the WAEC sale email to the agent: {}", e.toString());
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> sameSale(UUID agentId, String rid) {
        List<Object[]> r = em.createNativeQuery("SELECT transaction_code, quantity, gross_minor, commission_minor, delivery_email FROM agent_waec_sales WHERE agent_id = :a AND request_id = :r")
                .setParameter("a", agentId).setParameter("r", rid).getResultList();
        if (r.isEmpty()) throw new IllegalStateException("Please try again.");
        Object[] x = r.get(0);
        return result(x[0] == null ? "" : String.valueOf(x[0]), ((Number) x[1]).intValue(), ((Number) x[2]).longValue(), ((Number) x[3]).longValue(), String.valueOf(x[4]));
    }

    private static Map<String, Object> result(String code, int q, long gross, long commission, String email) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        m.put("transactionCode", code);
        m.put("quantity", q);
        m.put("totalMinor", gross);
        m.put("commissionMinor", commission);
        m.put("sentTo", mask(email));
        return m;
    }

    private static String sle(long minor) {
        return "SLE " + java.math.BigDecimal.valueOf(minor).movePointLeft(2).setScale(2).toPlainString();
    }

    static String mask(String email) {
        if (email == null || !email.contains("@")) return email;
        int at = email.indexOf('@');
        String local = email.substring(0, at);
        return (local.length() <= 2 ? local.substring(0, 1) : local.substring(0, 2)) + "***" + email.substring(at);
    }

    private static String clean(String s) {
        return s == null ? "" : CTRL.matcher(s).replaceAll(" ").trim().replaceAll("\\s+", " ");
    }
}
