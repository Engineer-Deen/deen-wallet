package com.glr.deenwallet.paylink;

import com.glr.deenwallet.auth.AuthService;
import com.glr.deenwallet.notification.NotificationService;
import com.glr.deenwallet.notification.PushNotificationService;
import com.glr.deenwallet.safety.MoneySafetyService;
import com.glr.deenwallet.transaction.BusinessDepositPayment;
import com.glr.deenwallet.transaction.TooManyRequestsException;
import com.glr.deenwallet.transaction.Transaction;
import com.glr.deenwallet.transaction.TransactionService;
import com.glr.deenwallet.user.User;
import com.glr.deenwallet.userwallet.UserWalletService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * A customer pays a partner deposit from their DeenWallet balance. The payment page asks for their DeenWallet account number, a request is sent to
 * that customer's app, and the customer confirms it with their PIN on a full screen that names the business and the amount. It is free: the amount
 * moves inside the wallet account from the customer's balance to the business wallet. A request that is not confirmed within 5 minutes is cancelled
 * and nothing is taken.
 */
@Service
public class BusinessWalletPayService {

    private static final Logger log = LoggerFactory.getLogger(BusinessWalletPayService.class);
    private static final int MINUTES = 5;

    @PersistenceContext
    private EntityManager em;

    private final TransactionService transactions;
    private final UserWalletService userWallet;
    private final AuthService auth;
    private final NotificationService notifications;
    private final PushNotificationService push;
    private final TransactionTemplate tx;
    private final MoneySafetyService safety;

    public BusinessWalletPayService(TransactionService transactions, UserWalletService userWallet, AuthService auth,
                                    NotificationService notifications, PushNotificationService push, TransactionTemplate tx,
                                    MoneySafetyService safety) {
        this.transactions = transactions;
        this.userWallet = userWallet;
        this.auth = auth;
        this.notifications = notifications;
        this.push = push;
        this.tx = tx;
        this.safety = safety;
    }

    private static String shortName(User u) {
        String full = u.getFullName() == null ? "" : u.getFullName().trim();
        if (full.isEmpty()) return "DeenWallet customer";
        String[] p = full.split("\\s+");
        return p.length == 1 ? p[0] : p[0] + " " + Character.toUpperCase(p[p.length - 1].charAt(0)) + ".";
    }

    private static String money(long minor) {
        return BigDecimal.valueOf(minor, 2).toPlainString();
    }

    /** Shows who an account number belongs to (first name and the first letter of the last name) so the customer can check it is theirs. */
    public String lookup(String account) {
        safety.requireOpenForCustomers();
        if (!userWallet.canSpend()) throw new IllegalStateException("Paying from a DeenWallet account is not available right now.");
        return shortName(userWallet.findCustomerByNumber(account));
    }

    /** Saves the payment and sends the request to the customer's app. */
    public Transaction start(BusinessDepositPayment p, String account) {
        safety.requireOpenForCustomers();
        if (!userWallet.canSpend()) throw new IllegalStateException("Paying from a DeenWallet account is not available right now.");
        final User payer = userWallet.findCustomerByNumber(account);
        if (payer.getId().equals(p.businessUserId())) throw new IllegalArgumentException("You cannot pay your own business.");
        long recent = ((Number) em.createNativeQuery("SELECT COUNT(*) FROM business_pay_prompts WHERE payer_user_id = :p AND created_at > now() - interval '10 minutes'")
                .setParameter("p", payer.getId()).getSingleResult()).longValue();
        if (recent >= 3) throw new TooManyRequestsException("This account has had too many payment requests. Please try again in a few minutes.");

        final Transaction t = transactions.initiateForBusinessWalletDeposit(p);
        final UUID id = UUID.randomUUID();
        final List<UUID> old = new ArrayList<>();
        tx.executeWithoutResult(st -> {
            @SuppressWarnings("unchecked")
            List<Object> o = em.createNativeQuery("SELECT CAST(transaction_id AS varchar) FROM business_pay_prompts WHERE payment_request_id = :r AND status = 'PENDING' FOR UPDATE")
                    .setParameter("r", p.requestId()).getResultList();
            for (Object x : o) old.add(UUID.fromString(String.valueOf(x)));
            em.createNativeQuery("UPDATE business_pay_prompts SET status = 'CANCELED', decided_at = now() WHERE payment_request_id = :r AND status = 'PENDING'")
                    .setParameter("r", p.requestId()).executeUpdate();
            em.createNativeQuery("INSERT INTO business_pay_prompts (id, payment_request_id, transaction_id, payer_user_id, business_user_id, business_name, amount_minor, expires_at) "
                    + "VALUES (:id, :r, :t, :p, :b, :n, :a, now() + (CAST(:m AS integer) * interval '1 minute'))")
                    .setParameter("id", id).setParameter("r", p.requestId()).setParameter("t", t.getId()).setParameter("p", payer.getId())
                    .setParameter("b", p.businessUserId()).setParameter("n", clip(p.businessName(), 120)).setParameter("a", p.amountMinor() + p.customerFeeMinor()).setParameter("m", MINUTES).executeUpdate();
        });
        for (UUID u : old) {
            try { transactions.cancelBusinessWalletPayment(u); } catch (RuntimeException e) { log.warn("Could not cancel old wallet payment {}: {}", u, e.toString()); }
        }
        try {
            String title = "Payment waiting for your approval";
            String msg = clip(p.businessName(), 60) + " is asking for SLE " + money(p.amountMinor() + p.customerFeeMinor()) + " from your DeenWallet balance. Open DeenWallet Transfer and confirm with your PIN. If this was not you, decline it.";
            notifications.create(payer.getId(), "PAY_PROMPT", title, msg, null, null);
            push.sendToUser(payer.getId(), title, msg, Map.of("type", "PAY_PROMPT", "promptId", id.toString()));
        } catch (RuntimeException e) {
            log.warn("Could not notify about payment request {}: {}", id, e.toString());
        }
        return t;
    }

    private static String clip(String s, int n) {
        String c = s == null ? "" : s.replaceAll("[\\p{Cntrl}<>]", " ").trim();
        return c.length() > n ? c.substring(0, n) : c;
    }

    /** The requests waiting for this customer's confirmation. */
    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> pending(UUID payerId) {
        List<Object[]> rows = em.createNativeQuery("SELECT CAST(id AS varchar), business_name, amount_minor, "
                + "CAST(EXTRACT(EPOCH FROM (expires_at - now())) AS bigint), COALESCE((SELECT t.fee_value FROM transactions t WHERE t.id = business_pay_prompts.transaction_id), 0) FROM business_pay_prompts "
                + "WHERE payer_user_id = :p AND status = 'PENDING' AND expires_at > now() ORDER BY created_at DESC LIMIT 3")
                .setParameter("p", payerId).getResultList();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object[] r : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r[0]);
            m.put("businessName", r[1]);
            m.put("amountMinor", ((Number) r[2]).longValue());
            m.put("secondsLeft", Math.max(0L, ((Number) r[3]).longValue()));
            m.put("feeMinor", ((Number) r[4]).longValue());
            out.add(m);
        }
        return out;
    }

    /** The customer confirms with their PIN: the balance is debited and the business wallet credited in one step. */
    @SuppressWarnings("unchecked")
    public Map<String, Object> approve(UUID payerId, UUID promptId, String pin) {
        safety.requireOpenForCustomers();
        auth.verifyPin(payerId, pin);   // a wrong PIN is rejected here (and counted) before anything else happens
        final Object[] done = tx.execute(st -> {
            List<Object[]> r = em.createNativeQuery("SELECT status, CAST(transaction_id AS varchar), amount_minor, business_name, (expires_at < now()) FROM business_pay_prompts "
                    + "WHERE id = :i AND payer_user_id = :p FOR UPDATE").setParameter("i", promptId).setParameter("p", payerId).getResultList();
            if (r.isEmpty()) throw new IllegalArgumentException("This payment request was not found.");
            Object[] x = r.get(0);
            if (!"PENDING".equals(String.valueOf(x[0]))) throw new IllegalStateException("This payment request is no longer open. No money was taken.");
            UUID txId = UUID.fromString(String.valueOf(x[1]));
            if (Boolean.TRUE.equals(x[4])) {
                em.createNativeQuery("UPDATE business_pay_prompts SET status = 'EXPIRED', decided_at = now() WHERE id = :i").setParameter("i", promptId).executeUpdate();
                transactions.cancelBusinessWalletPayment(txId);
                return new Object[] {"expired"};
            }
            String name = String.valueOf(x[3]);
            transactions.debitBusinessWalletPayment(txId, payerId, "Payment to " + name);
            em.createNativeQuery("UPDATE business_pay_prompts SET status = 'APPROVED', decided_at = now() WHERE id = :i").setParameter("i", promptId).executeUpdate();
            return new Object[] {"ok", txId, ((Number) x[2]).longValue(), name};
        });
        if (done == null || "expired".equals(done[0])) throw new IllegalStateException("This payment request has expired. No money was taken.");
        transactions.finishBusinessWalletPayment((UUID) done[1], payerId, "Payment to " + done[3]);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        m.put("businessName", done[3]);
        m.put("amountMinor", done[2]);
        return m;
    }

    /** The customer says no. Nothing is taken. */
    @SuppressWarnings("unchecked")
    public void decline(UUID payerId, UUID promptId) {
        tx.executeWithoutResult(st -> {
            List<Object[]> r = em.createNativeQuery("SELECT status, CAST(transaction_id AS varchar) FROM business_pay_prompts WHERE id = :i AND payer_user_id = :p FOR UPDATE")
                    .setParameter("i", promptId).setParameter("p", payerId).getResultList();
            if (r.isEmpty()) throw new IllegalArgumentException("This payment request was not found.");
            if (!"PENDING".equals(String.valueOf(r.get(0)[0]))) return;
            em.createNativeQuery("UPDATE business_pay_prompts SET status = 'DECLINED', decided_at = now() WHERE id = :i").setParameter("i", promptId).executeUpdate();
            transactions.cancelBusinessWalletPayment(UUID.fromString(String.valueOf(r.get(0)[1])));
        });
    }

    /** Closes a request that was not answered in time (called when the payment page asks, and every minute). */
    @SuppressWarnings("unchecked")
    public void expireDue(UUID transactionId) {
        tx.executeWithoutResult(st -> {
            List<Object> r = em.createNativeQuery("SELECT CAST(id AS varchar) FROM business_pay_prompts WHERE transaction_id = :t AND status = 'PENDING' AND expires_at < now() FOR UPDATE")
                    .setParameter("t", transactionId).getResultList();
            if (r.isEmpty()) return;
            em.createNativeQuery("UPDATE business_pay_prompts SET status = 'EXPIRED', decided_at = now() WHERE transaction_id = :t AND status = 'PENDING'").setParameter("t", transactionId).executeUpdate();
            transactions.cancelBusinessWalletPayment(transactionId);
        });
    }

    @Scheduled(fixedDelay = 60_000, initialDelay = 45_000)
    @SuppressWarnings("unchecked")
    public void expireAll() {
        try {
            List<Object> r = em.createNativeQuery("SELECT CAST(transaction_id AS varchar) FROM business_pay_prompts WHERE status = 'PENDING' AND expires_at < now() LIMIT 100").getResultList();
            for (Object o : r) expireDue(UUID.fromString(String.valueOf(o)));
        } catch (RuntimeException e) {
            log.warn("Could not close old payment requests: {}", e.toString());
        }
    }
}
