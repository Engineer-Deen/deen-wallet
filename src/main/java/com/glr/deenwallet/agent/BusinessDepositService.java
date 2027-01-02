package com.glr.deenwallet.agent;

import com.glr.deenwallet.paylink.PaymentRequestService;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Deposits of the Partner API. A partner asks for a deposit (an amount and its own reference); we answer with a payment page where the customer
 * pays with Orange Money or Africell Money. When the payment is confirmed, the amount minus the partner's fee is added to the business wallet
 * (see BusinessDepositSettlement). The partner's own reference makes a repeated request safe: the same reference returns the same deposit.
 */
@Service
public class BusinessDepositService {

    /** An error the Partner API shows as {"error": {"code", "message"}} with this HTTP status. */
    public static class ApiException extends RuntimeException {
        private final int status;
        private final String code;

        public ApiException(int status, String code, String message) {
            super(message);
            this.status = status;
            this.code = code;
        }

        public int status() { return status; }

        public String code() { return code; }
    }

    /** The deposit and whether this call made it (a repeated request returns the old deposit). */
    public record Result(Map<String, Object> deposit, boolean created) { }

    private static final Pattern REFERENCE = Pattern.compile("^[A-Za-z0-9._:\\-]{1,64}$");
    private static final long MAX_MINOR = 1_000_000_000L;   // SLE 10,000,000 in one deposit

    private static final String VIEW_SQL = "SELECT d.id, d.reference, d.description, COALESCE(d.customer_name, t.payer_name), d.amount_minor, d.fee_minor, d.net_minor, "
            + "CASE WHEN d.status = 'PENDING' AND d.expires_at < now() THEN 'EXPIRED' ELSE d.status END, "
            + "CAST(EXTRACT(EPOCH FROM d.expires_at) * 1000 AS bigint), CAST(EXTRACT(EPOCH FROM d.completed_at) * 1000 AS bigint), "
            + "CAST(EXTRACT(EPOCH FROM d.created_at) * 1000 AS bigint), p.slug, d.test, d.customer_fee_minor, t.transaction_code "
            + "FROM business_deposits d LEFT JOIN payment_requests p ON p.id = d.payment_request_id LEFT JOIN transactions t ON t.id = d.transaction_id ";

    @PersistenceContext
    private EntityManager em;

    private final TransactionTemplate tx;
    private final PaymentRequestService links;
    private final BusinessWebhookService webhooks;

    public BusinessDepositService(TransactionTemplate tx, PaymentRequestService links, BusinessWebhookService webhooks) {
        this.tx = tx;
        this.links = links;
        this.webhooks = webhooks;
    }

    private static String clean(String v, int max) {
        if (v == null) return "";
        String c = v.replaceAll("[\\p{Cntrl}<>]", " ").trim().replaceAll("\\s+", " ");
        return c.length() > max ? c.substring(0, max).trim() : c;
    }

    private static BigDecimal money(long minor) {
        return BigDecimal.valueOf(minor, 2);
    }

    @SuppressWarnings("unchecked")
    public Result create(UUID userId, BigDecimal amount, String reference, String description, String customerName, Integer expiresInMinutes, boolean live) {
        return createInternal(userId, amount, reference, description, customerName, expiresInMinutes, live, null);
    }

    /** One payment made on a business "Get paid" link: its own one-time deposit and payment page, linked to the link. Returns the deposit view. */
    public Map<String, Object> createForLink(UUID userId, UUID parentId, BigDecimal amount, String description, String customerName) {
        String ref = "GP-" + UUID.randomUUID().toString().replace("-", "").substring(0, 10).toUpperCase(java.util.Locale.ROOT);
        return createInternal(userId, amount, ref, description, customerName, 15, true, parentId).deposit();
    }

    @SuppressWarnings("unchecked")
    private Result createInternal(UUID userId, BigDecimal amount, String reference, String description, String customerName, Integer expiresInMinutes, boolean live, UUID parentId) {
        if (amount == null || amount.compareTo(BigDecimal.ONE) < 0 || amount.scale() > 2 && amount.stripTrailingZeros().scale() > 2) {
            throw new ApiException(400, "invalid_amount", "amount must be at least 1.00 and have at most 2 decimal places.");
        }
        final long amountMinor;
        try {
            amountMinor = amount.movePointRight(2).setScale(0, RoundingMode.UNNECESSARY).longValueExact();
        } catch (ArithmeticException e) {
            throw new ApiException(400, "invalid_amount", "amount must be at least 1.00 and have at most 2 decimal places.");
        }
        if (amountMinor > MAX_MINOR) throw new ApiException(400, "invalid_amount", "amount is too large.");
        final String ref = reference == null ? "" : reference.trim();
        if (!REFERENCE.matcher(ref).matches()) {
            throw new ApiException(400, "invalid_reference", "reference is required: 1 to 64 letters, digits, dots, dashes, underscores or colons.");
        }
        final String desc = clean(description, 120);
        final String cust = clean(customerName, 60);
        final int minutes = expiresInMinutes == null ? 60 : expiresInMinutes;
        if (minutes < 5 || minutes > 1440) throw new ApiException(400, "invalid_expiry", "expiresInMinutes must be between 5 and 1440.");

        Result r = tx.execute(st -> {
            // Locking the business row makes two deposits made at the same moment count one after the other against the daily limit.
            List<Object[]> acct = em.createNativeQuery("SELECT status, fee_bps, daily_limit_minor, business_name, customer_fee_bps, max_balance_minor, money_blocked FROM business_accounts WHERE user_id = :u FOR UPDATE")
                    .setParameter("u", userId).getResultList();
            if (acct.isEmpty() || !"APPROVED".equals(String.valueOf(acct.get(0)[0]))) {
                throw new ApiException(403, "account_inactive", "This business account is not active.");
            }
            if (Boolean.TRUE.equals(acct.get(0)[6])) {
                throw new ApiException(403, "account_paused", "Payments to this business are paused.");
            }
            int feeBps = ((Number) acct.get(0)[1]).intValue();
            long limit = ((Number) acct.get(0)[2]).longValue();
            String business = String.valueOf(acct.get(0)[3]);
            int custBps = ((Number) acct.get(0)[4]).intValue();

            List<Object[]> old = em.createNativeQuery(VIEW_SQL + "WHERE d.user_id = :u AND d.reference = :r AND d.test = :t").setParameter("u", userId).setParameter("r", ref).setParameter("t", !live).getResultList();
            if (!old.isEmpty()) {
                if (((Number) old.get(0)[4]).longValue() != amountMinor) {
                    throw new ApiException(409, "reference_already_used", "A deposit with this reference already exists with a different amount.");
                }
                return new Result(view(old.get(0)), false);
            }

            if (!live) {
                // Test mode: no payment page, no daily limit, no real money. The deposit is finished with the test call.
                long testFee = feeOf(amountMinor, feeBps);
                UUID testId = UUID.randomUUID();
                em.createNativeQuery("INSERT INTO business_deposits (id, user_id, reference, description, customer_name, amount_minor, fee_bps, fee_minor, net_minor, expires_at, test, customer_fee_bps, customer_fee_minor) "
                        + "VALUES (:id, :u, :ref, :d, :c, :a, :b, :f, :n, now() + (CAST(:m AS integer) * interval '1 minute'), true, :cb, :cf)")
                        .setParameter("id", testId).setParameter("u", userId).setParameter("ref", ref).setParameter("d", desc.isEmpty() ? null : desc)
                        .setParameter("c", cust.isEmpty() ? null : cust).setParameter("a", amountMinor).setParameter("b", feeBps).setParameter("f", testFee)
                        .setParameter("n", Math.max(0L, amountMinor - testFee)).setParameter("m", minutes)
                        .setParameter("cb", custBps).setParameter("cf", feeOf(amountMinor, custBps)).executeUpdate();
                webhooks.queueDepositCreated(userId, testId, false, ref, desc.isEmpty() ? null : desc, cust.isEmpty() ? null : cust, amountMinor);
                List<Object[]> madeTest = em.createNativeQuery(VIEW_SQL + "WHERE d.id = :i").setParameter("i", testId).getResultList();
                return new Result(view(madeTest.get(0)), true);
            }
            if (limit <= 0) throw new ApiException(403, "account_not_ready", "Your daily limit is not set yet. Please contact support.");
            if (amountMinor > limit) throw new ApiException(422, "above_limit", "amount is above your daily limit of " + money(limit).toPlainString() + ".");
            long used = ((Number) em.createNativeQuery("SELECT COALESCE(SUM(amount_minor), 0) FROM business_deposits WHERE user_id = :u AND NOT test AND created_at >= date_trunc('day', now()) "
                    + "AND (status = 'COMPLETED' OR (status = 'PENDING' AND expires_at > now()))").setParameter("u", userId).getSingleResult()).longValue();
            if (used + amountMinor > limit) throw new ApiException(422, "daily_limit_exceeded", "This deposit would go over your daily limit. Try again tomorrow or ask support to raise it.");

            // The business wallet limit: what it holds now, plus payments still open, plus this one, may not go over it. Only NEW payments are refused here;
            // money already paid is always credited, and refunds and withdrawals never pass through this check.
            long holdCap = ((Number) acct.get(0)[5]).longValue();
            if (holdCap > 0) {
                long holding = ((Number) em.createNativeQuery("SELECT balance_minor FROM business_accounts WHERE user_id = :u").setParameter("u", userId).getSingleResult()).longValue();
                long open = ((Number) em.createNativeQuery("SELECT COALESCE(SUM(amount_minor), 0) FROM business_deposits WHERE user_id = :u AND NOT test AND status = 'PENDING' AND expires_at > now()")
                        .setParameter("u", userId).getSingleResult()).longValue();
                if (holding + open + amountMinor > holdCap) throw new ApiException(422, "wallet_limit_reached", "This business cannot receive more payments at the moment. Please try again later.");
            }

            long fee = feeOf(amountMinor, feeBps);                 // taken from the business (normally nothing)
            long customerFee = feeOf(amountMinor, custBps);        // added on top, paid by the customer
            long reserve = Math.min(customerFee, payoutCharge(amountMinor));   // kept hidden: pays the provider's charge when the business withdraws
            long net = amountMinor - fee;
            if (net < 1) throw new ApiException(422, "invalid_amount", "amount is too small after the fee.");

            String title = desc.isEmpty() ? "Payment to " + business : desc;
            PaymentRequestService.BusinessLink link = links.createBusinessRequest(userId, business, title, amountMinor, minutes);
            if (parentId != null) {
                em.createNativeQuery("UPDATE payment_requests SET parent_id = :p WHERE id = :i").setParameter("p", parentId).setParameter("i", link.id()).executeUpdate();
            }
            UUID id = UUID.randomUUID();
            em.createNativeQuery("INSERT INTO business_deposits (id, user_id, reference, description, customer_name, amount_minor, fee_bps, fee_minor, net_minor, "
                    + "payment_request_id, expires_at, customer_fee_bps, customer_fee_minor, reserve_minor) VALUES (:id, :u, :ref, :d, :c, :a, :b, :f, :n, :pr, "
                    + "now() + (CAST(:m AS integer) * interval '1 minute'), :cb, :cf, :rs)")
                    .setParameter("id", id).setParameter("u", userId).setParameter("ref", ref).setParameter("d", desc.isEmpty() ? null : desc)
                    .setParameter("c", cust.isEmpty() ? null : cust).setParameter("a", amountMinor).setParameter("b", feeBps).setParameter("f", fee)
                    .setParameter("n", net).setParameter("pr", link.id()).setParameter("m", minutes)
                    .setParameter("cb", custBps).setParameter("cf", customerFee).setParameter("rs", reserve).executeUpdate();
            webhooks.queueDepositCreated(userId, id, true, ref, desc.isEmpty() ? null : desc, cust.isEmpty() ? null : cust, amountMinor);
            List<Object[]> made = em.createNativeQuery(VIEW_SQL + "WHERE d.id = :i").setParameter("i", id).getResultList();
            return new Result(view(made.get(0)), true);
        });
        return r;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> get(UUID userId, String idOrReference, boolean live) {
        List<Object[]> rows = List.of();
        String key = idOrReference == null ? "" : idOrReference.trim();
        try {
            UUID id = UUID.fromString(key);
            rows = em.createNativeQuery(VIEW_SQL + "WHERE d.user_id = :u AND d.id = :i AND d.test = :t").setParameter("u", userId).setParameter("i", id).setParameter("t", !live).getResultList();
        } catch (IllegalArgumentException notAnId) {
            // not an id: try it as the partner's own reference below
        }
        if (rows.isEmpty() && REFERENCE.matcher(key).matches()) {
            rows = em.createNativeQuery(VIEW_SQL + "WHERE d.user_id = :u AND d.reference = :r AND d.test = :t").setParameter("u", userId).setParameter("r", key).setParameter("t", !live).getResultList();
        }
        if (rows.isEmpty()) throw new ApiException(404, "not_found", "Deposit not found.");
        return view(rows.get(0));
    }

    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> recent(UUID userId, String reference, int limit, boolean live) {
        int n = Math.max(1, Math.min(50, limit));
        jakarta.persistence.Query q = reference == null || reference.isBlank()
                ? em.createNativeQuery(VIEW_SQL + "WHERE d.user_id = :u AND d.test = :t ORDER BY d.created_at DESC LIMIT " + n)
                : em.createNativeQuery(VIEW_SQL + "WHERE d.user_id = :u AND d.test = :t AND d.reference = :r ORDER BY d.created_at DESC LIMIT " + n).setParameter("r", reference.trim());
        q.setParameter("u", userId).setParameter("t", !live);
        List<Object[]> rows = q.getResultList();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object[] r : rows) out.add(view(r));
        return out;
    }

    /** One page of live deposits for the app, newest first. Returns up to limit + 1 rows so the caller can tell whether there are more. */
    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> page(UUID userId, int limit, int offset) {
        int n = Math.max(1, Math.min(100, limit)), o = Math.max(0, offset);
        List<Object[]> rows = em.createNativeQuery(VIEW_SQL + "WHERE d.user_id = :u AND d.test = false ORDER BY d.created_at DESC LIMIT " + (n + 1) + " OFFSET " + o).setParameter("u", userId).getResultList();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object[] r : rows) out.add(view(r));
        return out;
    }

    /** The business wallet: balance and the amount collected today. */
    public Map<String, Object> balance(UUID userId, boolean live) {
        if (!live) {
            Map<String, Object> z = new LinkedHashMap<>();
            z.put("currency", "SLE");
            z.put("balance", money(0));
            z.put("collectedToday", money(0));
            z.put("livemode", false);
            return z;
        }
        long bal = ((Number) em.createNativeQuery("SELECT COALESCE(MAX(balance_minor), 0) FROM business_accounts WHERE user_id = :u").setParameter("u", userId).getSingleResult()).longValue();
        long today = ((Number) em.createNativeQuery("SELECT COALESCE(SUM(amount_minor), 0) FROM business_deposits WHERE user_id = :u AND status = 'COMPLETED' "
                + "AND NOT test AND completed_at >= date_trunc('day', now())").setParameter("u", userId).getSingleResult()).longValue();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("currency", "SLE");
        m.put("balance", money(bal));
        m.put("collectedToday", money(today));
        return m;
    }

    /** The provider's payout charge on this amount (the platform's payout percent, 1% by default). */
    public static long payoutCharge(long amountMinor) {
        return BigDecimal.valueOf(amountMinor).multiply(com.glr.deenwallet.settings.PlatformSettings.fraction(com.glr.deenwallet.settings.PlatformSettings.WALLET_PAYOUT))
                .setScale(0, RoundingMode.HALF_UP).longValueExact();
    }

    /** What the card provider keeps on a card payment, in basis points of the amount (1%). */
    public static final int CARD_PROVIDER_BPS = 100;
    /** DeenWallet's own fee on a card payment (1.5%), swept to the main account. */
    public static final int CARD_OWN_BPS = 150;

    public static long feeOf(long amountMinor, int feeBps) {
        return BigDecimal.valueOf(amountMinor).multiply(BigDecimal.valueOf(feeBps)).divide(BigDecimal.valueOf(10_000L), 0, RoundingMode.HALF_UP).longValueExact();
    }

    /** Test mode only: marks a pending test deposit as paid and sends the webhook, so the partner can test the whole flow. */
    @SuppressWarnings("unchecked")
    public Map<String, Object> completeTest(UUID userId, String idOrReference) {
        UUID id = UUID.fromString(String.valueOf(get(userId, idOrReference, false).get("id")));
        tx.executeWithoutResult(st -> {
            List<Object[]> rows = em.createNativeQuery("SELECT reference, description, customer_name, amount_minor, fee_minor, net_minor, status FROM business_deposits "
                    + "WHERE id = :i AND user_id = :u AND test = true FOR UPDATE").setParameter("i", id).setParameter("u", userId).getResultList();
            if (rows.isEmpty()) throw new ApiException(404, "not_found", "Deposit not found.");
            Object[] r = rows.get(0);
            if (!"PENDING".equals(String.valueOf(r[6]))) throw new ApiException(409, "not_pending", "This test deposit is already completed.");
            em.createNativeQuery("UPDATE business_deposits SET status = 'COMPLETED', completed_at = now() WHERE id = :i").setParameter("i", id).executeUpdate();
            webhooks.queueDepositCompleted(userId, id, false, String.valueOf(r[0]), (String) r[1], (String) r[2],
                    ((Number) r[3]).longValue(), ((Number) r[4]).longValue(), ((Number) r[5]).longValue());
        });
        return get(userId, id.toString(), false);
    }

    private Map<String, Object> view(Object[] r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", String.valueOf(r[0]));
        m.put("reference", r[1]);
        m.put("description", r[2]);
        m.put("customerName", r[3]);
        m.put("currency", "SLE");
        m.put("amount", money(((Number) r[4]).longValue()));
        m.put("fee", money(((Number) r[5]).longValue()));
        m.put("customerFee", money(((Number) r[13]).longValue()));   // added on top for the customer
        m.put("totalToPay", money(((Number) r[4]).longValue() + ((Number) r[13]).longValue()));
        m.put("net", money(((Number) r[6]).longValue()));
        m.put("status", String.valueOf(r[7]).toLowerCase(java.util.Locale.ROOT));
        m.put("payUrl", r[11] == null ? null : links.payUrl(String.valueOf(r[11])));
        m.put("expiresAt", java.time.Instant.ofEpochMilli(((Number) r[8]).longValue()).toString());
        m.put("completedAt", r[9] == null ? null : java.time.Instant.ofEpochMilli(((Number) r[9]).longValue()).toString());
        m.put("createdAt", java.time.Instant.ofEpochMilli(((Number) r[10]).longValue()).toString());
        m.put("livemode", !Boolean.TRUE.equals(r[12]));
        m.put("paymentReference", r.length > 14 ? r[14] : null);
        return m;
    }
}
