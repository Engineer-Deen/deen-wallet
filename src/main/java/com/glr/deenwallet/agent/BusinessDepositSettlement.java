package com.glr.deenwallet.agent;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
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

    public BusinessDepositSettlement(BusinessWebhookService webhooks) {
        this.webhooks = webhooks;
    }

    /**
     * True when the deposit for this payment link is now completed by this payment (or already was, by this same payment).
     * False when it was already completed by a different payment or the amount does not match: the caller must not credit anything.
     */
    @SuppressWarnings("unchecked")
    public boolean settle(UUID paymentRequestId, UUID transactionId, long paidMinor) {
        List<Object[]> rows = em.createNativeQuery("SELECT id, user_id, amount_minor, fee_minor, net_minor, status, transaction_id FROM business_deposits "
                + "WHERE payment_request_id = :r FOR UPDATE").setParameter("r", paymentRequestId).getResultList();
        if (rows.isEmpty()) return false;
        Object[] d = rows.get(0);
        UUID depositId = UUID.fromString(String.valueOf(d[0]));
        UUID userId = UUID.fromString(String.valueOf(d[1]));
        long amount = ((Number) d[2]).longValue(), fee = ((Number) d[3]).longValue(), net = ((Number) d[4]).longValue();
        String status = String.valueOf(d[5]);
        if ("COMPLETED".equals(status)) return d[6] != null && transactionId.toString().equals(String.valueOf(d[6]));
        if (paidMinor != amount) return false;

        em.createNativeQuery("UPDATE business_deposits SET status = 'COMPLETED', transaction_id = :t, completed_at = now() WHERE id = :i")
                .setParameter("t", transactionId).setParameter("i", depositId).executeUpdate();
        em.createNativeQuery("UPDATE business_accounts SET balance_minor = balance_minor + :n, updated_at = now() WHERE user_id = :u")
                .setParameter("n", net).setParameter("u", userId).executeUpdate();
        long after = ((Number) em.createNativeQuery("SELECT balance_minor FROM business_accounts WHERE user_id = :u").setParameter("u", userId).getSingleResult()).longValue();
        em.createNativeQuery("INSERT INTO business_wallet_entries (id, user_id, kind, amount_minor, fee_minor, balance_after, deposit_id, note) "
                + "VALUES (:id, :u, 'DEPOSIT', :n, :f, :b, :d, :note)")
                .setParameter("id", UUID.randomUUID()).setParameter("u", userId).setParameter("n", net).setParameter("f", fee)
                .setParameter("b", after).setParameter("d", depositId).setParameter("note", "Deposit").executeUpdate();

        // Tell the partner (queued in this same transaction, sent by a background job).
        List<Object[]> info = em.createNativeQuery("SELECT reference, description, customer_name FROM business_deposits WHERE id = :i").setParameter("i", depositId).getResultList();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", depositId.toString());
        data.put("reference", info.get(0)[0]);
        data.put("description", info.get(0)[1]);
        data.put("customerName", info.get(0)[2]);
        data.put("currency", "SLE");
        data.put("amount", java.math.BigDecimal.valueOf(amount, 2));
        data.put("fee", java.math.BigDecimal.valueOf(fee, 2));
        data.put("net", java.math.BigDecimal.valueOf(net, 2));
        data.put("status", "completed");
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("id", UUID.randomUUID().toString());
        event.put("type", "deposit.completed");
        event.put("createdAt", java.time.Instant.now().toString());
        event.put("data", data);
        try {
            webhooks.queue(userId, "deposit.completed", depositId, new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(event));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
        return true;
    }
}
