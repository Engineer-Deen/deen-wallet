package com.glr.deenwallet.agent;

import com.glr.deenwallet.monime.CreatePayoutRequest;
import com.glr.deenwallet.monime.MonimeClient;
import com.glr.deenwallet.monime.Money;
import com.glr.deenwallet.monime.PayoutResult;
import com.glr.deenwallet.safety.MoneySafetyService;
import com.glr.deenwallet.settings.PlatformSettings;
import com.glr.deenwallet.user.User;
import com.glr.deenwallet.userwallet.UserWalletService;
import com.glr.deenwallet.wallet.WalletService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientResponseException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Withdrawals from the business wallet to mobile money or a bank account. The balance is taken first (amount plus the payout fee, the same fee as an
 * agent withdrawal), then the payout is sent from the wallet account, where the deposits were collected. A payout the provider refuses gives the money
 * back. Sending is safe to repeat: the payout key is fixed for each withdrawal.
 */
@Service
public class BusinessWithdrawalService {

    private static final Logger log = LoggerFactory.getLogger(BusinessWithdrawalService.class);

    @PersistenceContext
    private EntityManager em;

    private final TransactionTemplate tx;
    private final MonimeClient monimeClient;
    private final UserWalletService userWallet;
    private final WalletService walletService;
    private final MoneySafetyService safety;
    private final AgentWalletService agentWallet;
    private final BusinessWebhookService webhooks;

    public BusinessWithdrawalService(TransactionTemplate tx, MonimeClient monimeClient, UserWalletService userWallet, WalletService walletService,
                                     MoneySafetyService safety, AgentWalletService agentWallet, BusinessWebhookService webhooks) {
        this.tx = tx;
        this.monimeClient = monimeClient;
        this.userWallet = userWallet;
        this.walletService = walletService;
        this.safety = safety;
        this.agentWallet = agentWallet;
        this.webhooks = webhooks;
    }

    private static String money(long minor) {
        return "SLE " + BigDecimal.valueOf(minor, 2).toPlainString();
    }

    private static long feeOf(long minor) {
        return BigDecimal.valueOf(minor).multiply(PlatformSettings.fraction(PlatformSettings.WALLET_PAYOUT)).setScale(0, RoundingMode.HALF_UP).longValueExact();
    }

    private static String ref(UUID id) {
        return "BW-" + id.toString().replace("-", "").substring(0, 8).toUpperCase();
    }

    public Map<String, Object> withdraw(User agent, String method, String providerId, String destination, BigDecimal amount, String pin) {
        agentWallet.checkPin(agent.getId(), pin);   // also makes sure the agent account is approved
        safety.requireOpenForCustomers();
        if (!userWallet.canSpend()) throw new IllegalStateException("Withdrawals are not available right now. Please try again later.");
        final String m = method == null ? "" : method.trim().toLowerCase(java.util.Locale.ROOT);
        if (!m.equals("momo") && !m.equals("bank")) throw new IllegalArgumentException("Choose mobile money or bank.");
        final String provider = providerId == null ? "" : providerId.trim();
        final String dest = destination == null ? "" : destination.replaceAll("\\s+", "");
        final long minor;
        try {
            if (amount == null || amount.scale() > 2 && amount.stripTrailingZeros().scale() > 2) throw new ArithmeticException();
            minor = amount.movePointRight(2).setScale(0, RoundingMode.UNNECESSARY).longValueExact();
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException("Enter an amount of at least 1.00 (up to 2 decimals).");
        }
        if (minor < 100) throw new IllegalArgumentException("Enter an amount of at least 1.00 (up to 2 decimals).");
        if (minor > safety.maxSingleMinor()) throw new IllegalArgumentException("That is above the single withdrawal limit of " + money(safety.maxSingleMinor()) + ".");
        WalletService.Lookup l = walletService.lookup(agent, m, provider, dest);
        if (!l.ok()) throw new IllegalArgumentException(l.message() == null ? "This account could not be checked." : l.message());
        final String holder = l.holderName() == null || l.holderName().isBlank() ? null : (l.holderName().length() > 150 ? l.holderName().substring(0, 150) : l.holderName());
        final UUID id = UUID.randomUUID();
        final UUID userId = agent.getId();

        tx.executeWithoutResult(st -> {
            @SuppressWarnings("unchecked")
            List<Object[]> acct = em.createNativeQuery("SELECT status, balance_minor, withdraw_fee_bps, payout_reserve_minor, money_blocked FROM business_accounts WHERE user_id = :u FOR UPDATE").setParameter("u", userId).getResultList();
            if (acct.isEmpty() || !"APPROVED".equals(String.valueOf(acct.get(0)[0]))) throw new IllegalStateException("Your Developer account is not active.");
            if (Boolean.TRUE.equals(acct.get(0)[4])) throw new IllegalArgumentException("Withdrawals from your business wallet are paused while DeenWallet reviews your account. Please contact support.");
            long balance = ((Number) acct.get(0)[1]).longValue();
            final Charges c = charges(minor, ((Number) acct.get(0)[2]).intValue(), ((Number) acct.get(0)[3]).longValue());
            final long fee = c.businessFee();
            long used = ((Number) em.createNativeQuery("SELECT COALESCE(SUM(amount_minor), 0) FROM business_withdrawals WHERE user_id = :u "
                    + "AND created_at > now() - interval '24 hours' AND status <> 'FAILED'").setParameter("u", userId).getSingleResult()).longValue();
            if (used + minor > safety.maxDailyMinor()) {
                throw new IllegalArgumentException("This would go over the 24-hour withdrawal limit of " + money(safety.maxDailyMinor()) + " (already used " + money(used) + "). Try again later.");
            }
            if (minor + fee > balance) {
                throw new IllegalArgumentException("Your business wallet balance is " + money(balance) + ". You need " + money(minor + fee) + " (the amount plus the fee).");
            }
            em.createNativeQuery("UPDATE business_accounts SET balance_minor = balance_minor - :t, payout_reserve_minor = payout_reserve_minor - :rs, updated_at = now() WHERE user_id = :u")
                    .setParameter("t", minor + fee).setParameter("rs", c.fromReserve()).setParameter("u", userId).executeUpdate();
            entry(userId, "WITHDRAWAL", -(minor + fee), fee, id, "Withdrawal " + ref(id));
            em.createNativeQuery("INSERT INTO business_withdrawals (id, user_id, amount_minor, fee_minor, method, provider_id, destination, holder_name, reserve_used_minor) "
                            + "VALUES (:id, :u, :a, :f, :m, :p, :d, :h, :rs)")
                    .setParameter("id", id).setParameter("u", userId).setParameter("a", minor).setParameter("f", fee).setParameter("m", m)
                    .setParameter("p", provider).setParameter("d", dest).setParameter("h", holder).setParameter("rs", c.fromReserve()).executeUpdate();
        });
        log.info("Business withdrawal {} of {} started by {}", id, money(minor), agent.getEmail());
        webhooks.queueWithdrawal(id, "withdrawal.created");
        notifyOwner(id, "Withdrawal started", "Your business wallet withdrawal was received and is being sent.", false);
        submit(id);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("reference", ref(id));
        return out;
    }

    /** What a withdrawal costs: the business pays its agreed share (normally nothing); the hidden reserve pays the rest of the provider's charge. */
    private record Charges(long businessFee, long fromReserve) { }

    private static Charges charges(long minor, int withdrawBps, long reserve) {
        long provider = feeOf(minor);   // the provider's payout charge
        long share = Math.min(provider, BigDecimal.valueOf(minor).multiply(BigDecimal.valueOf(withdrawBps)).divide(BigDecimal.valueOf(10_000L), 0, RoundingMode.HALF_UP).longValueExact());
        long rest = provider - share;
        long fromReserve = Math.min(Math.max(reserve, 0L), rest);
        return new Charges(share, fromReserve);   // the business never pays the rest: if the reserve runs short, DeenWallet absorbs the provider charge
    }

    /** The fee a withdrawal of this amount would have, for the screen. */
    @SuppressWarnings("unchecked")
    public Map<String, Object> quote(UUID userId, BigDecimal amount) {
        long minor = amount == null ? 0L : amount.movePointRight(2).setScale(0, RoundingMode.HALF_UP).longValueExact();
        if (minor < 100) throw new IllegalArgumentException("Enter an amount of at least 1.00.");
        List<Object[]> a = em.createNativeQuery("SELECT withdraw_fee_bps, payout_reserve_minor FROM business_accounts WHERE user_id = :u").setParameter("u", userId).getResultList();
        if (a.isEmpty()) throw new IllegalStateException("Your Developer account is not active.");
        Charges c = charges(minor, ((Number) a.get(0)[0]).intValue(), ((Number) a.get(0)[1]).longValue());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("feeMinor", c.businessFee());
        m.put("totalMinor", minor + c.businessFee());
        return m;
    }

    /** Writes a ledger line with the balance after it. Joins the caller's transaction. */
    private void entry(UUID userId, String kind, long signedMinor, long fee, UUID withdrawalId, String note) {
        long after = ((Number) em.createNativeQuery("SELECT balance_minor FROM business_accounts WHERE user_id = :u").setParameter("u", userId).getSingleResult()).longValue();
        em.createNativeQuery("INSERT INTO business_wallet_entries (id, user_id, kind, amount_minor, fee_minor, balance_after, withdrawal_id, note) VALUES (:id, :u, :k, :a, :f, :b, :w, :n)")
                .setParameter("id", UUID.randomUUID()).setParameter("u", userId).setParameter("k", kind).setParameter("a", signedMinor).setParameter("f", fee)
                .setParameter("b", after).setParameter("w", withdrawalId).setParameter("n", note).executeUpdate();
    }

    /** Sends one open withdrawal to the payment provider. Safe to call again for the same withdrawal. */
    @SuppressWarnings("unchecked")
    void submit(UUID id) {
        List<Object[]> rows = em.createNativeQuery("SELECT status, monime_payout_id, amount_minor, method, provider_id, destination FROM business_withdrawals WHERE id = :i")
                .setParameter("i", id).getResultList();
        if (rows.isEmpty()) return;
        Object[] r = rows.get(0);
        String status = String.valueOf(r[0]);
        if ((!"PENDING".equals(status) && !"REVIEW".equals(status)) || r[1] != null) return;
        if (safety.isFrozen()) return;   // stays PENDING and is sent after money movement is resumed
        String source = userWallet.walletAccountId();
        if (source == null || source.isBlank()) {
            log.warn("Business withdrawal {} waits: the wallet account is not set up", id);
            return;
        }
        tx.executeWithoutResult(st -> em.createNativeQuery("UPDATE business_withdrawals SET attempts = attempts + 1, updated_at = now() WHERE id = :i").setParameter("i", id).executeUpdate());
        Money amount = new Money("SLE", ((Number) r[2]).longValue());
        CreatePayoutRequest req = "bank".equals(String.valueOf(r[3]))
                ? CreatePayoutRequest.toBank(amount, String.valueOf(r[4]), String.valueOf(r[5]), source.trim())
                : CreatePayoutRequest.toMobileMoney(amount, String.valueOf(r[4]), String.valueOf(r[5]), source.trim());
        try {
            PayoutResult p = monimeClient.createPayout(req, "bizwd-" + id);
            if (p == null || p.id() == null || p.id().isBlank()) {
                log.warn("Business withdrawal {}: no payout id from the provider; will retry with the same key", id);
                return;
            }
            tx.executeWithoutResult(st -> em.createNativeQuery("UPDATE business_withdrawals SET monime_payout_id = :p, updated_at = now() WHERE id = :i AND monime_payout_id IS NULL")
                    .setParameter("p", p.id()).setParameter("i", id).executeUpdate());
            apply(id, p);
        } catch (ResourceAccessException e) {
            log.warn("Business withdrawal {} timed out; will retry with the same key", id);
        } catch (RestClientResponseException e) {
            int s = e.getStatusCode().value();
            if (s == 429 || s == 408 || s == 409 || s >= 500) {
                log.warn("Business withdrawal {} got HTTP {}; will retry with the same key", id, s);
                return;
            }
            log.error("Business withdrawal {} rejected by the provider (HTTP {})", id, s);
            failAndReverse(id, "The payment provider rejected this withdrawal (HTTP " + s + ").");
        }
    }

    private void apply(UUID id, PayoutResult p) {
        String s = p.status() == null ? "" : p.status();
        if ("completed".equalsIgnoreCase(s)) {
            Integer changed = tx.execute(st -> em.createNativeQuery("UPDATE business_withdrawals SET status = 'COMPLETED', completed_at = now(), updated_at = now(), failure_reason = NULL "
                    + "WHERE id = :i AND status IN ('PENDING', 'REVIEW')").setParameter("i", id).executeUpdate());
            if (changed != null && changed > 0) {
                webhooks.queueWithdrawal(id, "withdrawal.completed");
                notifyOwner(id, "Withdrawal completed", "Your business wallet withdrawal was paid.", true);
            }
        } else if ("failed".equalsIgnoreCase(s) || "rejected".equalsIgnoreCase(s) || "canceled".equalsIgnoreCase(s)) {
            String reason = p.failureDetail() != null && p.failureDetail().message() != null ? p.failureDetail().message() : "The payment provider could not complete this withdrawal.";
            failAndReverse(id, reason.length() > 450 ? reason.substring(0, 450) : reason);
        }
    }

    /** Marks a withdrawal FAILED and gives the money (amount and fee) back to the business wallet. Safe to run twice. */
    private void failAndReverse(UUID id, String reason) {
        final AtomicBoolean changed = new AtomicBoolean(false);
        tx.executeWithoutResult(st -> {
            @SuppressWarnings("unchecked")
            List<Object[]> rows = em.createNativeQuery("SELECT status, user_id, amount_minor, fee_minor, reserve_used_minor FROM business_withdrawals WHERE id = :i FOR UPDATE").setParameter("i", id).getResultList();
            if (rows.isEmpty()) return;
            Object[] r = rows.get(0);
            if (!"PENDING".equals(String.valueOf(r[0])) && !"REVIEW".equals(String.valueOf(r[0]))) return;
            UUID userId = UUID.fromString(String.valueOf(r[1]));
            long back = ((Number) r[2]).longValue() + ((Number) r[3]).longValue();
            em.createNativeQuery("UPDATE business_withdrawals SET status = 'FAILED', failure_reason = :r, updated_at = now() WHERE id = :i").setParameter("r", reason).setParameter("i", id).executeUpdate();
            em.createNativeQuery("UPDATE business_accounts SET balance_minor = balance_minor + :b, payout_reserve_minor = payout_reserve_minor + :rs, updated_at = now() WHERE user_id = :u")
                    .setParameter("b", back).setParameter("rs", ((Number) r[4]).longValue()).setParameter("u", userId).executeUpdate();
            entry(userId, "WITHDRAWAL_REVERSAL", back, 0, id, "Withdrawal " + ref(id) + " failed - money returned");
            changed.set(true);
        });
        if (changed.get()) webhooks.queueWithdrawal(id, "withdrawal.failed");
        if (changed.get()) notifyOwner(id, "Withdrawal failed", "Your business wallet withdrawal could not be completed. The money was returned to your business wallet.", true);
    }

    @SuppressWarnings("unchecked")
    private void notifyOwner(UUID id, String title, String intro, boolean email) {
        try {
            List<Object[]> rows = em.createNativeQuery("SELECT user_id, amount_minor, fee_minor, method, destination, holder_name FROM business_withdrawals WHERE id = :i").setParameter("i", id).getResultList();
            if (rows.isEmpty()) return;
            Object[] r = rows.get(0);
            String[][] lines = new String[][]{
                    {"Reference", ref(id)}, {"Amount", money(((Number) r[1]).longValue())}, {"Fee", ((Number) r[2]).longValue() == 0 ? "Free" : money(((Number) r[2]).longValue())},
                    {"To", ("bank".equals(String.valueOf(r[3])) ? "Bank " : "Mobile money ") + r[4] + (r[5] == null ? "" : " (" + r[5] + ")")}};
            UUID owner = UUID.fromString(String.valueOf(r[0]));
            if (email) walletService.notifyAgent(owner, title, intro, lines);
            else walletService.notifyAgentInApp(owner, title, intro, lines);
        } catch (RuntimeException e) {
            log.warn("Could not queue the withdrawal email for {}: {}", id, e.toString());
        }
    }

    /** Every minute: send withdrawals that were not accepted yet, and ask the provider about the ones in progress. */
    @Scheduled(fixedDelay = 60_000, initialDelay = 50_000)
    @SuppressWarnings("unchecked")
    public void reconcile() {
        List<Object[]> open;
        try {
            open = em.createNativeQuery("SELECT id, monime_payout_id, attempts, created_at FROM business_withdrawals WHERE status IN ('PENDING', 'REVIEW') ORDER BY created_at LIMIT 50").getResultList();
        } catch (RuntimeException e) {
            log.warn("Business withdrawals could not be read: {}", e.toString());
            return;
        }
        for (Object[] r : open) {
            UUID id = UUID.fromString(String.valueOf(r[0]));
            try {
                if (r[1] == null) {
                    Instant created = r[3] instanceof Timestamp t ? t.toInstant() : null;
                    if (created != null && created.plusSeconds(45).isAfter(Instant.now())) continue;
                    if (((Number) r[2]).intValue() >= 12) {
                        tx.executeWithoutResult(st -> em.createNativeQuery("UPDATE business_withdrawals SET status = 'REVIEW', failure_reason = :r, updated_at = now() WHERE id = :i AND status = 'PENDING'")
                                .setParameter("r", "The payment service did not confirm this withdrawal after several tries. Please contact support before trying again.").setParameter("i", id).executeUpdate());
                        safety.alertOnce("bizwd-review:" + id, "WALLET_WITHDRAWAL", "Business withdrawal needs a look", "Withdrawal " + ref(id) + " was not confirmed by the payment service after several tries.");
                        continue;
                    }
                    submit(id);
                } else {
                    PayoutResult p = monimeClient.getPayout(String.valueOf(r[1]));
                    if (p != null) apply(id, p);
                }
            } catch (RuntimeException e) {
                log.warn("Business withdrawal {} could not be checked: {}", id, e.toString());
            }
        }
    }

    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> recent(UUID userId) {
        List<Map<String, Object>> r = page(userId, 20, 0);
        return r.size() > 20 ? r.subList(0, 20) : r;
    }

    /** One page, newest first. Returns up to limit + 1 rows so the caller can tell whether there are more. */
    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> page(UUID userId, int limit, int offset) {
        int n = Math.max(1, Math.min(100, limit)), o = Math.max(0, offset);
        List<Object[]> rows = em.createNativeQuery("SELECT id, amount_minor, fee_minor, method, destination, holder_name, status, failure_reason, CAST(EXTRACT(EPOCH FROM created_at) * 1000 AS bigint) "
                + "FROM business_withdrawals WHERE user_id = :u ORDER BY created_at DESC LIMIT " + (n + 1) + " OFFSET " + o).setParameter("u", userId).getResultList();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object[] r : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            UUID id = UUID.fromString(String.valueOf(r[0]));
            m.put("id", id.toString());
            m.put("reference", ref(id));
            m.put("amount", BigDecimal.valueOf(((Number) r[1]).longValue(), 2));
            m.put("fee", BigDecimal.valueOf(((Number) r[2]).longValue(), 2));
            m.put("method", r[3]);
            m.put("destination", r[4]);
            m.put("holderName", r[5]);
            m.put("status", String.valueOf(r[6]).toLowerCase(java.util.Locale.ROOT));
            m.put("failureReason", r[7]);
            m.put("createdAt", ((Number) r[8]).longValue());
            out.add(m);
        }
        return out;
    }
}
