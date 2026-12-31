package com.glr.deenwallet.agent;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import com.glr.deenwallet.user.User;
import com.glr.deenwallet.user.UserRepository;
import com.glr.deenwallet.wallet.WalletMailer;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Finishes a partner deposit when its payment is confirmed: marks the deposit completed, adds what is left after the partner fee to the business
 * wallet and writes the ledger line. It joins the caller's database transaction (the payment is marked completed in the same commit) and uses
 * no other service, so the payment code can call it without a circular dependency.
 */
@Service
public class BusinessDepositSettlement {

    @PersistenceContext
    private EntityManager em;

    private final BusinessWebhookService webhooks;
    private final UserRepository users;
    private final WalletMailer mailer;

    public BusinessDepositSettlement(BusinessWebhookService webhooks, UserRepository users, WalletMailer mailer) {
        this.webhooks = webhooks;
        this.users = users;
        this.mailer = mailer;
    }

    /** The "Payment received" email to the business owner, sent only after the payment is safely saved. Never breaks the payment. */
    private void emailOwner(UUID userId, String who, String reference, UUID depositId, long amount, long fee, long net) {
        Runnable send = () -> {
            try {
                User owner = users.findById(userId).orElse(null);
                if (owner == null || owner.getEmail() == null) return;
                mailer.sendAgentNoticeEmail(owner, "Payment received", who + " paid you. The money has been added to your business wallet.", new String[][]{
                        {"Customer", who}, {"Reference", reference}, {"Amount", sle(amount)},
                        {"Fee", fee == 0 ? "Free" : sle(fee)}, {"Added to your wallet", sle(net)}, {"Payment ID", String.valueOf(depositId)}});
            } catch (RuntimeException ignored) {
                // an email problem must never undo a payment
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    send.run();
                }
            });
        } else {
            send.run();
        }
    }

    private static String sle(long minor) {
        return "SLE " + String.format(java.util.Locale.US, "%,.2f", minor / 100.0);
    }

    /**
     * True when the deposit for this payment link is now completed by this payment (or already was, by this same payment).
     * False when it was already completed by a different payment or the amount does not match: the caller must not credit anything.
     */
    @SuppressWarnings("unchecked")
    public boolean settle(UUID paymentRequestId, UUID transactionId, long paidMinor, long customerFeeMinor, long providerFeeMinor, long ownFeeMinor) {
        List<Object[]> rows = em.createNativeQuery("SELECT id, user_id, amount_minor, fee_minor, net_minor, status, transaction_id FROM business_deposits "
                + "WHERE payment_request_id = :r FOR UPDATE").setParameter("r", paymentRequestId).getResultList();
        if (rows.isEmpty()) return false;
        Object[] d = rows.get(0);
        UUID depositId = UUID.fromString(String.valueOf(d[0]));
        UUID userId = UUID.fromString(String.valueOf(d[1]));
        long amount = ((Number) d[2]).longValue(), fee = ((Number) d[3]).longValue(), net = ((Number) d[4]).longValue();
        // The hidden withdrawal reserve is what is left of the fee the customer paid after the provider and DeenWallet took their parts.
        long reserve = Math.max(0L, customerFeeMinor - providerFeeMinor - (ownFeeMinor - fee));
        String status = String.valueOf(d[5]);
        if ("COMPLETED".equals(status)) return d[6] != null && transactionId.toString().equals(String.valueOf(d[6]));
        if (paidMinor != amount) return false;

        em.createNativeQuery("UPDATE business_deposits SET status = 'COMPLETED', transaction_id = :t, completed_at = now() WHERE id = :i")
                .setParameter("t", transactionId).setParameter("i", depositId).executeUpdate();
        em.createNativeQuery("UPDATE business_accounts SET balance_minor = balance_minor + :n, payout_reserve_minor = payout_reserve_minor + :r, updated_at = now() WHERE user_id = :u")
                .setParameter("n", net).setParameter("r", reserve).setParameter("u", userId).executeUpdate();
        long after = ((Number) em.createNativeQuery("SELECT balance_minor FROM business_accounts WHERE user_id = :u").setParameter("u", userId).getSingleResult()).longValue();
        em.createNativeQuery("INSERT INTO business_wallet_entries (id, user_id, kind, amount_minor, fee_minor, balance_after, deposit_id, note) "
                + "VALUES (:id, :u, 'DEPOSIT', :n, :f, :b, :d, :note)")
                .setParameter("id", UUID.randomUUID()).setParameter("u", userId).setParameter("n", net).setParameter("f", fee)
                .setParameter("b", after).setParameter("d", depositId).setParameter("note", "Deposit").executeUpdate();

        // Tell the partner (queued in this same transaction, sent by a background job).
        List<Object[]> info = em.createNativeQuery("SELECT reference, description, COALESCE(customer_name, (SELECT payer_name FROM transactions WHERE id = :t)) FROM business_deposits WHERE id = :i").setParameter("i", depositId).setParameter("t", transactionId).getResultList();
        String who = info.get(0)[2] == null || String.valueOf(info.get(0)[2]).isBlank() ? "A customer" : String.valueOf(info.get(0)[2]);
        String money = "SLE " + String.format(java.util.Locale.US, "%,.2f", net / 100.0);
        em.createNativeQuery("INSERT INTO notifications (id, user_id, type, title, message, is_read, created_at) VALUES (:id, :u, 'AGENT', 'Business deposit received', :m, false, now())")
                .setParameter("id", UUID.randomUUID()).setParameter("u", userId)
                .setParameter("m", who + " paid you. " + money + " was added to your business wallet.\nReference: " + info.get(0)[0]).executeUpdate();
        emailOwner(userId, who, String.valueOf(info.get(0)[0]), depositId, amount, fee, net);
        webhooks.queueDepositCompleted(userId, depositId, true, String.valueOf(info.get(0)[0]), (String) info.get(0)[1], (String) info.get(0)[2], amount, fee, net);
        return true;
    }
}
