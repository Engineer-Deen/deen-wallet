package com.glr.deenwallet.crypto;

import com.fasterxml.jackson.databind.JsonNode;
import com.glr.deenwallet.kyc.KycLimitService;
import com.glr.deenwallet.notification.NotificationService;
import com.glr.deenwallet.notification.PushNotificationService;
import com.glr.deenwallet.safety.MoneySafetyService;
import com.glr.deenwallet.user.User;
import com.glr.deenwallet.user.UserRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * "Withdraw from crypto wallet": the customer sends USDT or USDC to a one-off address from HoneyCoin and HoneyCoin pays leones to
 * the Orange Money / Africell Money number they give. DeenWallet never holds the crypto or the money. On by default (it also needs
 * the HoneyCoin keys); CRYPTO_WITHDRAW_ENABLED=false in the env file switches it off. Limits: set by a super admin in Fees & Limits.
 * Success is never taken from a webhook: the order is always re-read from HoneyCoin first.
 */
@Service
public class CryptoWithdrawService {

    private static final Logger log = LoggerFactory.getLogger(CryptoWithdrawService.class);
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String REF_CHARS = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";

    private static final String COLUMNS = "w.id, w.reference, w.asset, w.chain, w.crypto_amount, w.operator, w.phone, w.status, w.deposit_address, "
            + "w.expected_amount, w.expires_at, w.deposit_tx_id, w.refund_tx_id, w.failure_reason, CAST(EXTRACT(EPOCH FROM w.created_at) * 1000 AS bigint), "
            + "CAST(EXTRACT(EPOCH FROM w.updated_at) * 1000 AS bigint), w.provider_tx_id, w.user_id";

    private final HoneyCoinClient honey;
    private final KycLimitService kyc;
    private final UserRepository users;
    private final MoneySafetyService safety;
    private final TransactionTemplate tx;
    private final NotificationService notifications;
    private final PushNotificationService push;

    @PersistenceContext
    private EntityManager em;

    @Value("${CRYPTO_WITHDRAW_ENABLED:true}")
    private boolean enabled;
    /** The withdraw limits come from Fees & Limits. */
    private static BigDecimal minCoin() { return com.glr.deenwallet.settings.PlatformSettings.get(com.glr.deenwallet.settings.PlatformSettings.WD_MIN); }
    private static BigDecimal maxCoin() { return com.glr.deenwallet.settings.PlatformSettings.get(com.glr.deenwallet.settings.PlatformSettings.WD_MAX); }
    @Value("${CRYPTO_REQUIRE_KYC:true}")
    private boolean requireKyc;
    /** The payout worth limits in leones (HoneyCoin's own limits for Sierra Leone mobile money are 5 to 15,000). Set in Fees & Limits. */
    private static long minPayoutSle() { return com.glr.deenwallet.settings.PlatformSettings.get(com.glr.deenwallet.settings.PlatformSettings.WD_MIN_SLE).longValueExact(); }
    private static long maxPayoutSle() { return com.glr.deenwallet.settings.PlatformSettings.get(com.glr.deenwallet.settings.PlatformSettings.WD_MAX_SLE).longValueExact(); }

    private final Map<UUID, Object> userLocks = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastChecked = new ConcurrentHashMap<>();

    public CryptoWithdrawService(HoneyCoinClient honey, KycLimitService kyc, UserRepository users, MoneySafetyService safety,
                                 TransactionTemplate tx, NotificationService notifications, PushNotificationService push) {
        this.honey = honey;
        this.kyc = kyc;
        this.users = users;
        this.safety = safety;
        this.tx = tx;
        this.notifications = notifications;
        this.push = push;
    }

    public static class CreateRequest {
        private BigDecimal amount;
        private String asset;
        private String chain;
        private String operator;
        private String phone;
        private String refundAddress;

        public BigDecimal getAmount() { return amount; }
        public void setAmount(BigDecimal v) { this.amount = v; }
        public String getAsset() { return asset; }
        public void setAsset(String v) { this.asset = v; }
        public String getChain() { return chain; }
        public void setChain(String v) { this.chain = v; }
        public String getOperator() { return operator; }
        public void setOperator(String v) { this.operator = v; }
        public String getPhone() { return phone; }
        public void setPhone(String v) { this.phone = v; }
        public String getRefundAddress() { return refundAddress; }
        public void setRefundAddress(String v) { this.refundAddress = v; }
    }

    /** What the screen needs: is it on, who may use it, the coin limits and the networks and operators. */
    public Map<String, Object> config(UUID userId) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", enabled && honey.configured());
        m.put("sandbox", honey.sandbox());
        m.put("needsVerification", requireKyc && !kyc.isVerified(userId));
        m.put("minAmount", minCoin());
        m.put("maxAmount", maxCoin());
        m.put("minPayoutSle", minPayoutSle());
        m.put("maxPayoutSle", maxPayoutSle());
        m.put("assets", CryptoOrderService.assetList(true));
        m.put("operators", CryptoOrderService.operatorList());
        return m;
    }

    /** Indicative leones only. The final amount is set by HoneyCoin's rate and fee when the coin arrives. */
    public Map<String, Object> quote(BigDecimal amount, String assetId) {
        requireEnabled();
        String asset = CryptoOrderService.parseAsset(assetId);
        if (amount == null || amount.signum() <= 0) throw new IllegalArgumentException("Enter how much " + asset + " you will send.");
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("asset", asset);
        Double rate = honey.fxRate(asset);
        Double sle = null;
        if (rate != null) {
            double coin = amount.doubleValue();
            sle = rate > 1 ? coin * rate : coin / rate;   // a rate above 1 means leones per coin
        }
        m.put("estimatedSle", sle == null ? null : Math.floor(sle * 100) / 100.0);
        m.put("note", "About this much. HoneyCoin's rate and fee when your coin arrives decide the final amount.");
        return m;
    }

    public Map<String, Object> create(UUID userId, CreateRequest b) {
        requireEnabled();
        safety.requireOpenForCustomers();
        User u = users.findById(userId).orElseThrow(() -> new IllegalArgumentException("User not found"));
        if (!u.isActive() || u.isLocked() || !u.isEmailVerified()) {
            throw new IllegalStateException("Your account cannot use this service right now.");
        }
        if (requireKyc && !kyc.isVerified(userId)) {
            throw new IllegalStateException("Verify your identity (ID check) in Profile to use this service.");
        }
        final String asset = CryptoOrderService.parseAsset(b.getAsset());
        String chain = b.getChain() == null ? "" : b.getChain().trim().toUpperCase();
        if (!CryptoOrderService.offrampChainIds().contains(chain)) throw new IllegalArgumentException("Choose the network you will send " + asset + " on.");
        BigDecimal amount = b.getAmount();
        if (amount == null || amount.signum() <= 0 || amount.scale() > 6) throw new IllegalArgumentException("Enter how much " + asset + " you will send.");
        if (amount.compareTo(minCoin()) < 0) throw new IllegalArgumentException("The smallest amount is " + minCoin().stripTrailingZeros().toPlainString() + " " + asset + ".");
        if (amount.compareTo(maxCoin()) > 0) throw new IllegalArgumentException("The largest amount is " + maxCoin().stripTrailingZeros().toPlainString() + " " + asset + ".");
        // The payout is limited per transaction (leones). With the indicative rate we refuse an amount that would land outside it,
        // before the customer sends anything. When the rate is unavailable HoneyCoin's own check applies.
        Double rate = honey.fxRate(asset);
        if (rate != null) {
            double est = rate > 1 ? amount.doubleValue() * rate : amount.doubleValue() / rate;
            if (est < minPayoutSle()) throw new IllegalArgumentException("That is too small to pay out. A withdrawal must be worth at least SLE " + minPayoutSle() + ". Send a little more " + asset + ".");
            if (est > maxPayoutSle()) throw new IllegalArgumentException("That is more than one payout allows. A withdrawal can be worth at most SLE " + String.format("%,d", maxPayoutSle()) + ". Send less " + asset + " or split it.");
        }
        String operator = b.getOperator() == null ? "" : b.getOperator().trim().toLowerCase();
        if (!CryptoOrderService.operatorIds().contains(operator)) throw new IllegalArgumentException("Choose Orange Money or Africell Money.");
        String typed = (b.getPhone() == null ? "" : b.getPhone()).replaceAll("\\D", "");
        if (typed.length() == 8) typed = "232" + typed;
        else if (typed.length() == 9 && typed.startsWith("0")) typed = "232" + typed.substring(1);
        final String digits = typed;
        if (!digits.startsWith("232") || digits.length() != 11) {
            throw new IllegalArgumentException("Enter the Orange Money or Africell Money number that will receive the money, like 76 123456.");
        }
        String refund = b.getRefundAddress() == null ? "" : b.getRefundAddress().trim();
        // Required: if a payout fails the coin goes back here. Without it HoneyCoin would return it to the sending address, which is
        // wrong for exchange and custodial wallets.
        if (!CryptoOrderService.validAddress(chain, refund)) {
            throw new IllegalArgumentException("Enter a wallet address you control, on the same network, where your coin is returned if the payout fails.");
        }
        String name = u.getFullName() == null || u.getFullName().isBlank() ? "DeenWallet customer" : u.getFullName().trim();
        final String accountName = name.length() > 100 ? name.substring(0, 100) : name;
        final String amountText = amount.stripTrailingZeros().toPlainString();

        final String reference;
        final UUID id = UUID.randomUUID();
        synchronized (userLocks.computeIfAbsent(userId, k -> new Object())) {
            long open = count("SELECT COUNT(*) FROM crypto_withdrawals WHERE user_id = :u AND status IN ('CREATED','PENDING') "
                    + "AND created_at > now() - interval '3 hours'", "u", userId);
            if (open >= 2) throw new IllegalStateException("You already have withdrawals waiting for your coin. Finish or wait for them to expire first.");
            reference = newReference();
            tx.executeWithoutResult(st -> em.createNativeQuery(
                    "INSERT INTO crypto_withdrawals (id, user_id, reference, asset, chain, crypto_amount, operator, phone, account_name, refund_address, status) "
                            + "VALUES (:id, :u, :r, :as, :c, :a, :o, :p, :n, NULLIF(:rf, ''), 'CREATED')")
                    .setParameter("id", id).setParameter("u", userId).setParameter("r", reference).setParameter("as", asset).setParameter("c", chain)
                    .setParameter("a", amountText).setParameter("o", operator).setParameter("p", "+" + digits).setParameter("n", accountName)
                    .setParameter("rf", refund).executeUpdate());
        }

        final HoneyCoinClient.OfframpStart s;
        try {
            s = honey.createOfframp(amount.doubleValue(), asset, chain, operator, digits, accountName, reference, u.getEmail(), refund.isEmpty() ? null : refund);
        } catch (HoneyCoinClient.HoneyCoinException e) {
            if (e.definite()) {
                setFailed(id, "The payment provider refused this withdrawal.");
                throw new IllegalStateException("We could not start this withdrawal. Please check the amount and try again later.");
            }
            // Unknown outcome (timeout or lost reply): look the withdrawal up by our reference rather than creating a second one.
            log.warn("Crypto withdrawal {} could not be confirmed with the provider: {}", reference, e.getMessage());
            if (resolveLost(id, reference)) {
                Object[] row = loadOwned(userId, id);
                if ("PENDING".equals(String.valueOf(row[7]))) return view(row);
            }
            throw new IllegalStateException("We could not start this withdrawal right now. Nothing was taken. Please try again in a few minutes.");
        }
        markStarted(id, s);
        return view(loadOwned(userId, id));
    }

    private void markStarted(UUID id, HoneyCoinClient.OfframpStart s) {
        tx.executeWithoutResult(st -> em.createNativeQuery(
                "UPDATE crypto_withdrawals SET provider_tx_id = :p, deposit_address = :ad, expected_amount = NULLIF(:ea, ''), expires_at = NULLIF(:ex, 0), status = 'PENDING', updated_at = now() "
                        + "WHERE id = :id AND status = 'CREATED'")
                .setParameter("p", s.transactionId()).setParameter("ad", s.address()).setParameter("ea", s.expectedAmount() == null ? "" : s.expectedAmount())
                .setParameter("ex", Math.max(0L, s.expiresAtMs())).setParameter("id", id).executeUpdate());
    }

    /**
     * A withdrawal the app already closed turned out to exist at HoneyCoin. Keep its ids so webhooks and checks can follow it (a deposit may
     * still arrive and a refund may be due), and tell an admin. The status stays failed here: the customer was never shown this address.
     */
    private void linkLate(UUID id, HoneyCoinClient.OfframpStart s) {
        final int[] n = new int[1];
        tx.executeWithoutResult(st -> n[0] = em.createNativeQuery(
                "UPDATE crypto_withdrawals SET provider_tx_id = :p, deposit_address = :ad, expected_amount = NULLIF(:ea, ''), expires_at = NULLIF(:ex, 0), updated_at = now() "
                        + "WHERE id = :id AND status = 'FAILED' AND provider_tx_id IS NULL")
                .setParameter("p", s.transactionId()).setParameter("ad", s.address()).setParameter("ea", s.expectedAmount() == null ? "" : s.expectedAmount())
                .setParameter("ex", Math.max(0L, s.expiresAtMs())).setParameter("id", id).executeUpdate());
        if (n[0] > 0) {
            @SuppressWarnings("unchecked")
            List<Object> ref = em.createNativeQuery("SELECT reference FROM crypto_withdrawals WHERE id = :id").setParameter("id", id).getResultList();
            String r = ref.isEmpty() ? String.valueOf(id) : String.valueOf(ref.get(0));
            safety.alertOnce("cryptowdlate:" + r, "CRYPTO_WD_LATE_RECORD", "Closed crypto withdrawal exists at HoneyCoin",
                    "Withdrawal " + r + " was closed in the app but HoneyCoin has it (transaction " + s.transactionId() + "). The customer was not shown its address. "
                            + "It is now followed for a deposit or refund; check it in Crypto Orders > Withdrawals.");
        }
    }

    /**
     * After a lost or timed-out reply: asks HoneyCoin for the withdrawal by our reference instead of creating another one. If it exists
     * with a deposit address it is adopted (the customer can open it from the list); if HoneyCoin has no record, or none the customer
     * could use, the order is closed. Nothing is closed when HoneyCoin cannot be reached: the check runs again later. Returns true when settled.
     */
    private boolean resolveLost(UUID id, String reference) {
        final HoneyCoinClient.OfframpStart s;
        try {
            s = honey.findOfframp(reference);
        } catch (RuntimeException e) {
            // Unknown (provider unreachable, 400, unexpected answer, no recognisable address): leave the order unchanged and try again later.
            log.warn("Could not look up crypto withdrawal {} at the provider yet: {}", reference, e.toString());
            if (e instanceof HoneyCoinClient.HoneyCoinException he && he.status() == -2) {
                safety.alertOnce("cryptowdlookup:" + reference, "CRYPTO_WD_LOOKUP_UNREADABLE", "HoneyCoin withdrawal record has an unknown address field",
                        "Withdrawal " + reference + " exists at HoneyCoin but its deposit address was not in a field we recognise. The customer was not shown it. "
                                + "Check the HoneyCoin dashboard; the order is closed after 30 minutes if it stays unresolved.");
            }
            return false;
        }
        if (s != null) {
            markStarted(id, s);
            linkLate(id, s);
            return true;
        }
        // HoneyCoin answered 404: it has no such withdrawal, and the customer was never shown an address, so no coin can have been sent for it.
        tx.executeWithoutResult(st -> em.createNativeQuery(
                "UPDATE crypto_withdrawals SET status = 'FAILED', failure_reason = 'This withdrawal could not be started. Nothing was taken. Start again.', "
                        + "completed_at = now(), updated_at = now() WHERE id = :id AND status = 'CREATED' AND provider_tx_id IS NULL")
                .setParameter("id", id).executeUpdate());
        return true;
    }

    public Map<String, Object> status(UUID userId, UUID id) {
        Object[] row = loadOwned(userId, id);
        String st = String.valueOf(row[7]);
        if (("PENDING".equals(st) || "CREATED".equals(st)) && row[16] != null) {
            long now = System.currentTimeMillis();
            Long last = lastChecked.get(id);
            if (last == null || now - last > 4000) {
                if (lastChecked.size() > 2000) lastChecked.clear();
                lastChecked.put(id, now);
                refreshFromProvider(id);
                row = loadOwned(userId, id);
            }
        }
        return view(row);
    }

    public List<Map<String, Object>> history(UUID userId) {
        @SuppressWarnings("unchecked")
        List<Object[]> rows = em.createNativeQuery("SELECT " + COLUMNS + " FROM crypto_withdrawals w WHERE w.user_id = :u ORDER BY w.created_at DESC LIMIT 30")
                .setParameter("u", userId).getResultList();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object[] r : rows) out.add(view(r));
        return out;
    }

    /** Called by the webhook controller after the secret was checked. Only a nudge: the order is re-read from the provider. */
    public void handleWebhook(JsonNode body) {
        JsonNode d = body.path("data");
        String ref = d.path("externalReference").asText("");
        String pid = d.path("transactionId").asText("");
        if (ref.isBlank() && pid.isBlank()) return;
        // Match by our reference, or by HoneyCoin's transaction id when the reference is missing.
        @SuppressWarnings("unchecked")
        List<Object> ids = em.createNativeQuery("SELECT CAST(id AS text) FROM crypto_withdrawals WHERE reference = :r OR provider_tx_id = :p")
                .setParameter("r", ref).setParameter("p", pid).getResultList();
        if (ids.isEmpty()) return;   // not ours (for example an event for another product)
        UUID id = UUID.fromString(String.valueOf(ids.get(0)));
        if (!pid.isBlank()) {
            // Remember HoneyCoin's id so even an order the app already closed is followed (late deposit, payout or refund).
            tx.executeWithoutResult(st -> em.createNativeQuery("UPDATE crypto_withdrawals SET provider_tx_id = COALESCE(provider_tx_id, :p) WHERE id = :id")
                    .setParameter("p", pid).setParameter("id", id).executeUpdate());
        }
        refreshFromProvider(id);
    }

    /** Asks the provider what really happened and records it. Safe to call any time, any number of times. */
    public void refreshFromProvider(UUID id) {
        try {
            @SuppressWarnings("unchecked")
            List<Object> p = em.createNativeQuery("SELECT provider_tx_id FROM crypto_withdrawals WHERE id = :id").setParameter("id", id).getResultList();
            if (p.isEmpty() || p.get(0) == null) return;
            apply(id, honey.getOfframp(String.valueOf(p.get(0))));
        } catch (RuntimeException e) {
            log.warn("Could not check crypto withdrawal {} with the provider: {}", id, e.toString());
        }
    }

    /**
     * Before a withdrawal is turned to completed: the provider's record must be OUR withdrawal. It must carry our externalReference (required
     * when the app had already closed the order, otherwise checked when present). For an order the app had closed, the type (offramp), coin
     * (senderCurrency), network (chain, compared in canonical upper case), amount (senderAmount) and payout number must ALL be present and match:
     * a field HoneyCoin does not report is not verified, so the order goes to an admin instead. Returns the first problem, or null.
     */
    private String verify(UUID id, HoneyCoinClient.OfframpTx t) {
        String problem = verifyFields(id, t);
        // One structured line per verification, success or not, for investigation: reference, HoneyCoin transaction id, the compared values and the result.
        try {
            @SuppressWarnings("unchecked")
            List<Object[]> o = em.createNativeQuery("SELECT reference, provider_tx_id, status, crypto_amount, expected_amount FROM crypto_withdrawals WHERE id = :id")
                    .setParameter("id", id).getResultList();
            Object[] r = o.isEmpty() ? new Object[5] : o.get(0);
            String acct = t.account() == null ? null : t.account().replaceAll("\\D", "");
            log.info("crypto_withdrawal_verify at={} reference={} providerTx={} appStatus={} result={} problem={} | ours: requested={} instructed={} | honeycoin: externalReference={} type={} coin={} chain={} senderAmount={} expectedAmount={} payoutNumberEnd={}",
                    java.time.Instant.now(), r[0], r[1], r[2], problem == null ? "VERIFIED" : "MISMATCH", problem, r[3], r[4],
                    t.externalReference(), t.type(), t.asset(), t.chain(), t.amount(), t.expectedAmount(),
                    acct == null ? null : acct.substring(Math.max(0, acct.length() - 3)));
        } catch (RuntimeException e) {
            log.warn("Could not write the verification log line for crypto withdrawal {}: {}", id, e.toString());
        }
        return problem;
    }

    private String verifyFields(UUID id, HoneyCoinClient.OfframpTx t) {
        @SuppressWarnings("unchecked")
        List<Object[]> rows = em.createNativeQuery("SELECT status, reference, asset, chain, crypto_amount, expected_amount, phone FROM crypto_withdrawals WHERE id = :id")
                .setParameter("id", id).getResultList();
        if (rows.isEmpty()) return "the order is missing";
        Object[] r = rows.get(0);
        boolean closed = "FAILED".equals(String.valueOf(r[0]));
        String ref = String.valueOf(r[1]);
        if (t.externalReference() != null && !t.externalReference().equals(ref)) return "the reference " + t.externalReference() + " is not ours";
        if (!closed) return null;
        if (t.externalReference() == null) return "HoneyCoin's record shows no reference";
        if (t.type() == null) return "HoneyCoin's record shows no type";
        if (!t.type().trim().equalsIgnoreCase("offramp")) return "the type is " + t.type();
        if (t.asset() == null) return "HoneyCoin's record shows no coin (senderCurrency)";
        if (!t.asset().trim().toUpperCase().equals(String.valueOf(r[2]).toUpperCase())) return "the coin is " + t.asset();
        if (t.chain() == null) return "HoneyCoin's record shows no network (chain)";
        if (!t.chain().trim().toUpperCase().equals(String.valueOf(r[3]).toUpperCase())) return "the network is " + t.chain();
        if (t.amount() == null) return "HoneyCoin's record shows no amount (senderAmount)";
        // Compared with the amount the customer was actually told to send (HoneyCoin's exact amount when it gave one, otherwise what was requested).
        String instructed = r[5] != null ? String.valueOf(r[5]) : String.valueOf(r[4]);
        try {
            if (new BigDecimal(t.amount().trim()).compareTo(new BigDecimal(instructed)) != 0) return "the amount is " + t.amount() + " but the customer was told to send " + instructed;
            if (t.expectedAmount() != null && r[5] != null && new BigDecimal(t.expectedAmount().trim()).compareTo(new BigDecimal(instructed)) != 0) {
                return "the exact amount is " + t.expectedAmount() + " but the customer was told to send " + instructed;
            }
        } catch (NumberFormatException e) {
            return "the amount is unreadable";
        }
        if (t.account() == null) return "HoneyCoin's record shows no payout number";
        String theirs = t.account().replaceAll("\\D", "");
        String ours = String.valueOf(r[6]).replaceAll("\\D", "");
        if (theirs.length() < 8 || !ours.endsWith(theirs.substring(theirs.length() - 8))) return "the payout number is different";
        return null;
    }

    private void apply(UUID id, HoneyCoinClient.OfframpTx t) {
        if (t.state().equals("SUCCESSFUL")) {
            String problem = verify(id, t);
            if (problem != null) {
                // Not recorded as completed: an admin must look at it first.
                log.warn("Crypto withdrawal {} not marked completed: {}", id, problem);
                safety.alertOnce("cryptowdmismatch:" + id, "CRYPTO_WD_MISMATCH", "HoneyCoin record does not match a crypto withdrawal",
                        "HoneyCoin reports a successful off-ramp for withdrawal " + id + " but " + problem + ", so it was NOT marked completed. "
                                + "Check it in Crypto Orders > Withdrawals and in the HoneyCoin dashboard.");
                return;
            }
        }
        final String[] was = new String[1];
        final Object[][] info = new Object[1][];
        tx.executeWithoutResult(st -> {
            @SuppressWarnings("unchecked")
            List<Object[]> rows = em.createNativeQuery("SELECT status, user_id, reference, asset, crypto_amount FROM crypto_withdrawals WHERE id = :id FOR UPDATE")
                    .setParameter("id", id).getResultList();
            if (rows.isEmpty()) return;
            Object[] r = rows.get(0);
            String cur = String.valueOf(r[0]);
            if (cur.equals("SUCCESSFUL")) return;
            if (t.state().equals("SUCCESSFUL")) {
                em.createNativeQuery("UPDATE crypto_withdrawals SET status = 'SUCCESSFUL', deposit_tx_id = COALESCE(NULLIF(:d, ''), deposit_tx_id), failure_reason = NULL, "
                                + "completed_at = now(), updated_at = now() WHERE id = :id")
                        .setParameter("d", t.depositTxId() == null ? "" : t.depositTxId()).setParameter("id", id).executeUpdate();
                was[0] = cur;
                info[0] = r;
            } else if (t.state().equals("FAILED")) {
                // A refund hash can appear after the failure: keep recording it.
                em.createNativeQuery("UPDATE crypto_withdrawals SET refund_tx_id = COALESCE(NULLIF(:rf, ''), refund_tx_id), deposit_tx_id = COALESCE(NULLIF(:d, ''), deposit_tx_id), updated_at = now() WHERE id = :id")
                        .setParameter("rf", t.refundTxId() == null ? "" : t.refundTxId()).setParameter("d", t.depositTxId() == null ? "" : t.depositTxId())
                        .setParameter("id", id).executeUpdate();
                if (cur.equals("CREATED") || cur.equals("PENDING")) {
                    em.createNativeQuery("UPDATE crypto_withdrawals SET status = 'FAILED', failure_reason = :f, completed_at = now(), updated_at = now() WHERE id = :id")
                            .setParameter("f", clip(t.failureReason() == null ? "The withdrawal was not completed." : t.failureReason(), 280)).setParameter("id", id).executeUpdate();
                    was[0] = cur;
                    info[0] = r;
                }
            } else if (cur.equals("CREATED")) {
                em.createNativeQuery("UPDATE crypto_withdrawals SET status = 'PENDING', updated_at = now() WHERE id = :id").setParameter("id", id).executeUpdate();
            }
        });
        if (was[0] == null || info[0] == null) return;
        UUID userId = UUID.fromString(String.valueOf(info[0][1]));
        String ref = String.valueOf(info[0][2]);
        if (t.state().equals("SUCCESSFUL")) {
            if (was[0].equals("FAILED")) {
                safety.alert("CRYPTO_WD_LATE_SUCCESS", "Crypto withdrawal succeeded after it was marked failed",
                        "Withdrawal " + ref + " was marked failed but the provider says it was paid out. It is now shown as completed.");
            }
            notifyUser(userId, ref, "CRYPTO_WITHDRAWN", "Withdrawal complete",
                    "Your withdrawal " + ref + " is complete. The money has been sent to your mobile money number.", id);
        } else {
            if (t.depositTxId() != null && !t.depositTxId().isBlank()) {
                // The customer's coin reached HoneyCoin but the payout failed: HoneyCoin refunds it, and an admin should watch that it happens.
                safety.alertOnce("cryptowd:" + ref, "CRYPTO_WD_PAYOUT_FAILED", "Crypto withdrawal payout failed after the coin arrived",
                        "Withdrawal " + ref + " received the customer's coin but the leone payout failed. HoneyCoin should refund it on-chain. "
                                + "Open Crypto Orders > Withdrawals and check that a refund transaction appears; otherwise contact HoneyCoin.");
            }
            notifyUser(userId, ref, "CRYPTO_WITHDRAW_FAILED", "Withdrawal not completed",
                    "Your withdrawal " + ref + " was not completed. If you already sent " + info[0][3] + ", HoneyCoin is returning it to your wallet. "
                            + "Open the withdrawal to see when the refund is sent. Contact support with this reference if it does not arrive.", id);
        }
    }

    /** Closes a withdrawal that the customer's account could not fund: nothing was sent to its address. */
    void abandon(UUID id, String reason) {
        setFailed(id, reason);
    }

    private void setFailed(UUID id, String reason) {
        tx.executeWithoutResult(st -> em.createNativeQuery(
                "UPDATE crypto_withdrawals SET status = 'FAILED', failure_reason = :f, completed_at = now(), updated_at = now() WHERE id = :id AND status IN ('CREATED','PENDING')")
                .setParameter("f", reason).setParameter("id", id).executeUpdate());
    }

    private void notifyUser(UUID userId, String ref, String type, String title, String msg, UUID orderId) {
        try {
            notifications.create(userId, type, title, msg, null, ref);
            push.sendToUser(userId, title, msg, Map.of("type", type, "orderId", orderId.toString()));
        } catch (RuntimeException e) {
            log.warn("Could not notify {} about crypto withdrawal {}: {}", userId, ref, e.toString());
        }
    }

    /** Every two minutes: check waiting withdrawals and close ones whose address expired. A late success from the provider still turns it to completed. */
    @Scheduled(fixedDelay = 120_000, initialDelay = 100_000)
    public void reconcile() {
        if (!honey.configured()) return;
        try {
            @SuppressWarnings("unchecked")
            List<Object> waiting = em.createNativeQuery("SELECT CAST(id AS text) FROM crypto_withdrawals WHERE status = 'PENDING' "
                    + "AND provider_tx_id IS NOT NULL AND updated_at < now() - interval '20 seconds' ORDER BY created_at LIMIT 30").getResultList();
            for (Object o : waiting) refreshFromProvider(UUID.fromString(String.valueOf(o)));
            // The address stops working at expires_at (about an hour); after a grace period the withdrawal is shown as expired.
            tx.executeWithoutResult(st -> em.createNativeQuery(
                    "UPDATE crypto_withdrawals SET status = 'FAILED', failure_reason = 'The time to send your coin ran out. If you already sent it, do not send again: contact support with this reference and it will be sorted out. If you did not send anything, nothing was taken.', "
                            + "completed_at = now(), updated_at = now() WHERE status = 'PENDING' AND ((expires_at IS NOT NULL AND expires_at < (EXTRACT(EPOCH FROM now()) * 1000) - 600000) "
                            + "OR (expires_at IS NULL AND created_at < now() - interval '3 hours'))").executeUpdate());
            // Withdrawals whose start reply was lost: ask HoneyCoin for them by reference and adopt or close them.
            @SuppressWarnings("unchecked")
            List<Object[]> lost = em.createNativeQuery("SELECT CAST(id AS text), reference FROM crypto_withdrawals WHERE status = 'CREATED' AND provider_tx_id IS NULL "
                    + "AND created_at < now() - interval '1 minute' ORDER BY created_at LIMIT 30").getResultList();
            for (Object[] l : lost) resolveLost(UUID.fromString(String.valueOf(l[0])), String.valueOf(l[1]));
            // A failed withdrawal whose coin arrived must get a refund: keep asking HoneyCoin for the refund hash, and alert an admin if it is still missing after 6 hours.
            @SuppressWarnings("unchecked")
            List<Object[]> unrefunded = em.createNativeQuery("SELECT CAST(id AS text), reference, (completed_at < now() - interval '6 hours') FROM crypto_withdrawals "
                    + "WHERE status = 'FAILED' AND deposit_tx_id IS NOT NULL AND refund_tx_id IS NULL AND completed_at > now() - interval '14 days' "
                    + "AND updated_at < now() - interval '15 minutes' ORDER BY completed_at LIMIT 30").getResultList();
            for (Object[] u : unrefunded) {
                refreshFromProvider(UUID.fromString(String.valueOf(u[0])));
                if (Boolean.TRUE.equals(u[2]) && count("SELECT COUNT(*) FROM crypto_withdrawals WHERE id = CAST(:i AS uuid) AND refund_tx_id IS NULL", "i", String.valueOf(u[0])) > 0) {
                    safety.alertOnce("cryptowdrefund:" + u[1], "CRYPTO_WD_REFUND_MISSING", "Crypto withdrawal refund still missing",
                            "Withdrawal " + u[1] + " failed after the customer's coin arrived, and HoneyCoin has shown no refund transaction after 6 hours. "
                                    + "Contact HoneyCoin with the provider transaction id (Crypto Orders > Withdrawals) so the coin is returned.");
                }
            }
            tx.executeWithoutResult(st -> em.createNativeQuery(
                    "UPDATE crypto_withdrawals SET status = 'FAILED', failure_reason = 'We could not confirm this withdrawal with HoneyCoin, so it is closed in the app. Do not send any coin for it. If you already sent coin, contact support with this reference.', "
                            + "completed_at = now(), updated_at = now() WHERE status = 'CREATED' AND created_at < now() - interval '30 minutes'").executeUpdate());
            // Closing here only closes the app's copy: HoneyCoin may still have the withdrawal. Keep looking for it by reference for a day, and keep
            // re-reading failed ones that have a provider id for two days, so a late transaction, deposit or refund is still seen and an admin alerted.
            @SuppressWarnings("unchecked")
            List<Object[]> closed = em.createNativeQuery("SELECT CAST(id AS text), reference FROM crypto_withdrawals WHERE status = 'FAILED' AND provider_tx_id IS NULL "
                    + "AND failure_reason LIKE 'We could not confirm%' AND completed_at > now() - interval '24 hours' AND updated_at < now() - interval '15 minutes' "
                    + "ORDER BY completed_at LIMIT 30").getResultList();
            for (Object[] c : closed) {
                resolveLost(UUID.fromString(String.valueOf(c[0])), String.valueOf(c[1]));
                tx.executeWithoutResult(st -> em.createNativeQuery("UPDATE crypto_withdrawals SET updated_at = now() WHERE id = CAST(:i AS uuid) AND provider_tx_id IS NULL")
                        .setParameter("i", String.valueOf(c[0])).executeUpdate());
            }
            @SuppressWarnings("unchecked")
            List<Object> late = em.createNativeQuery("SELECT CAST(id AS text) FROM crypto_withdrawals WHERE status = 'FAILED' AND provider_tx_id IS NOT NULL "
                    + "AND deposit_tx_id IS NULL AND completed_at > now() - interval '2 days' AND updated_at < now() - interval '15 minutes' ORDER BY completed_at LIMIT 30").getResultList();
            for (Object o : late) {
                refreshFromProvider(UUID.fromString(String.valueOf(o)));
                tx.executeWithoutResult(st -> em.createNativeQuery("UPDATE crypto_withdrawals SET updated_at = now() WHERE id = CAST(:i AS uuid) AND deposit_tx_id IS NULL")
                        .setParameter("i", String.valueOf(o)).executeUpdate());
            }
        } catch (RuntimeException e) {
            log.warn("Crypto withdrawal reconcile run failed: {}", e.toString());
        }
    }

    private void requireEnabled() {
        if (!enabled || !honey.configured()) throw new IllegalStateException("Withdrawing from a crypto wallet is not available right now. Please try again later.");
    }

    private long count(String sql, String name, Object value) {
        return ((Number) em.createNativeQuery(sql).setParameter(name, value).getSingleResult()).longValue();
    }

    private String newReference() {
        for (int attempt = 0; attempt < 12; attempt++) {
            StringBuilder sb = new StringBuilder("WD");
            for (int i = 0; i < 8; i++) sb.append(REF_CHARS.charAt(RANDOM.nextInt(REF_CHARS.length())));
            String r = sb.toString();
            if (count("SELECT COUNT(*) FROM crypto_withdrawals WHERE reference = :r", "r", r) == 0) return r;
        }
        throw new IllegalStateException("Could not create the request right now. Please try again.");
    }

    private Object[] loadOwned(UUID userId, UUID id) {
        @SuppressWarnings("unchecked")
        List<Object[]> rows = em.createNativeQuery("SELECT " + COLUMNS + " FROM crypto_withdrawals w WHERE w.id = :id AND w.user_id = :u")
                .setParameter("id", id).setParameter("u", userId).getResultList();
        if (rows.isEmpty()) throw new IllegalArgumentException("Withdrawal not found.");
        return rows.get(0);
    }

    /** What the customer sees. */
    private Map<String, Object> view(Object[] r) {
        String st = String.valueOf(r[7]);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", String.valueOf(r[0]));
        m.put("reference", r[1]);
        m.put("asset", r[2]);
        m.put("chain", r[3]);
        m.put("chainName", CryptoOrderService.chainName(String.valueOf(r[3])));
        m.put("amount", r[9] != null ? r[9] : r[4]);
        m.put("operator", CryptoOrderService.operatorName(String.valueOf(r[5])));
        m.put("phone", maskPhone(String.valueOf(r[6])));
        m.put("status", st);
        String phase;
        String message;
        switch (st) {
            case "SUCCESSFUL":
                phase = "done";
                message = "Done. The money has been sent to your mobile money number.";
                break;
            case "FAILED":
                phase = "failed";
                message = r[13] == null ? "This withdrawal was not completed." : String.valueOf(r[13]);
                // A refund counts as done only once HoneyCoin shows its transaction.
                if (r[11] != null) {
                    message += r[12] != null ? " Your coin has been returned to your wallet."
                            : " Your coin reached HoneyCoin and is being returned to your wallet. This can take a little while. Contact support with this reference if it does not arrive.";
                }
                break;
            default:
                phase = "waiting";
                message = "Send exactly " + (r[9] != null ? r[9] : r[4]) + " " + r[2] + " to the address below on the " + CryptoOrderService.chainName(String.valueOf(r[3]))
                        + " network. Your money is sent as soon as it arrives.";
        }
        m.put("phase", phase);
        m.put("message", message);
        if ("waiting".equals(phase)) {
            m.put("depositAddress", r[8]);
            m.put("expiresAt", r[10] == null ? null : ((Number) r[10]).longValue());
        }
        m.put("refundSent", r[12] != null);
        m.put("createdAt", ((Number) r[14]).longValue());
        m.put("updatedAt", ((Number) r[15]).longValue());
        return m;
    }

    private static String maskPhone(String phone) {
        if (phone == null || phone.length() < 7) return phone;
        return phone.substring(0, 4) + " ••• ••" + phone.substring(phone.length() - 3);
    }

    private static String clip(String s, int max) {
        return s == null ? null : (s.length() > max ? s.substring(0, max) : s);
    }
}
