package com.glr.deenwallet.crypto;

import com.fasterxml.jackson.databind.JsonNode;
import com.glr.deenwallet.auth.AuthService;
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
 * Money leaving a crypto virtual account: SEND to any wallet address, and WITHDRAW to mobile money (leones, through HoneyCoin's off-ramp).
 * Every request is protected the same way:
 *  - the customer's PIN is checked here on the server (three wrong PINs lock the account, as everywhere else);
 *  - the request id makes a repeated request return the first result instead of sending twice;
 *  - the money is held (a negative ledger row) under a lock on the wallet BEFORE anything is sent, so two requests at once cannot spend the same coin;
 *  - a definite refusal by HoneyCoin releases the hold; a lost or unclear answer keeps the hold (status REVIEW) and alerts an admin,
 *    because the transfer may have gone out. REVIEW rows are matched against HoneyCoin's own list automatically.
 * Each network has its own wallet, so only the balance on the chosen network can be sent from it.
 */
@Service
public class CryptoAccountTransferService {

    private static final Logger log = LoggerFactory.getLogger(CryptoAccountTransferService.class);

    /** Send limits come from Fees & Limits. */
    static BigDecimal minSend() { return com.glr.deenwallet.settings.PlatformSettings.get(com.glr.deenwallet.settings.PlatformSettings.SEND_MIN); }
    static BigDecimal maxSend() { return com.glr.deenwallet.settings.PlatformSettings.get(com.glr.deenwallet.settings.PlatformSettings.SEND_MAX); }
    /** All sends and withdrawals of one customer together, in the last 24 hours (USDT and USDC are both counted as one dollar). */
    static BigDecimal maxDay() { return com.glr.deenwallet.settings.PlatformSettings.get(com.glr.deenwallet.settings.PlatformSettings.SEND_DAY); }

    private static final String ENTRY_COLUMNS = "CAST(e.id AS text), e.kind, e.status, e.asset, w.chain, e.amount_micro, e.to_address, CAST(e.withdrawal_id AS text), e.failure_reason, "
            + "(SELECT COALESCE(-SUM(f.amount_micro), 0) FROM crypto_account_entries f WHERE f.user_id = e.user_id AND f.provider_tx_id = 'fee:' || CAST(e.request_id AS text) AND f.status <> 'FAILED')";

    private final HoneyCoinClient honey;
    private final CryptoAccountService accounts;
    private final CryptoWithdrawService withdrawals;
    private final AuthService auth;
    private final KycLimitService kyc;
    private final UserRepository users;
    private final MoneySafetyService safety;
    private final TransactionTemplate tx;
    private final NotificationService notifications;
    private final PushNotificationService push;

    @PersistenceContext
    private EntityManager em;

    public CryptoAccountTransferService(HoneyCoinClient honey, CryptoAccountService accounts, CryptoWithdrawService withdrawals, AuthService auth,
                                        KycLimitService kyc, UserRepository users, MoneySafetyService safety, TransactionTemplate tx,
                                        NotificationService notifications, PushNotificationService push) {
        this.honey = honey;
        this.accounts = accounts;
        this.withdrawals = withdrawals;
        this.auth = auth;
        this.kyc = kyc;
        this.users = users;
        this.safety = safety;
        this.tx = tx;
        this.notifications = notifications;
        this.push = push;
    }

    public static class SendRequest {
        private String chain;
        private String to;
        private BigDecimal amount;
        private String pin;
        private String requestId;
        public String getChain() { return chain; }
        public void setChain(String v) { this.chain = v; }
        public String getTo() { return to; }
        public void setTo(String v) { this.to = v; }
        public BigDecimal getAmount() { return amount; }
        public void setAmount(BigDecimal v) { this.amount = v; }
        public String getPin() { return pin; }
        public void setPin(String v) { this.pin = v; }
        public String getRequestId() { return requestId; }
        public void setRequestId(String v) { this.requestId = v; }
    }

    public static class WithdrawRequest {
        private String chain;
        private BigDecimal amount;
        private String operator;
        private String phone;
        private String pin;
        private String requestId;
        public String getChain() { return chain; }
        public void setChain(String v) { this.chain = v; }
        public BigDecimal getAmount() { return amount; }
        public void setAmount(BigDecimal v) { this.amount = v; }
        public String getOperator() { return operator; }
        public void setOperator(String v) { this.operator = v; }
        public String getPhone() { return phone; }
        public void setPhone(String v) { this.phone = v; }
        public String getPin() { return pin; }
        public void setPin(String v) { this.pin = v; }
        public String getRequestId() { return requestId; }
        public void setRequestId(String v) { this.requestId = v; }
    }

    /** What a request was checked to be: the coin, the network, the amount and the wallet it leaves from. */
    private record Plan(String asset, String chain, BigDecimal amount, long micro, UUID requestId, UUID walletId, String providerWalletId, String address, long feeMicro) { }

    // ---------- send ----------

    public Map<String, Object> send(UUID userId, String assetId, SendRequest b) {
        Plan p = plan(userId, assetId, b.getChain(), b.getAmount(), b.getRequestId(), com.glr.deenwallet.settings.PlatformSettings.CFEE_SEND);
        Map<String, Object> again = existing(userId, p.requestId());
        if (again != null) return again;
        String to = b.getTo() == null ? "" : b.getTo().trim();
        if (!CryptoOrderService.validAddress(p.chain(), to)) {
            throw new IllegalArgumentException("That is not a valid " + CryptoAccountService.chainLabel(p.chain()) + " address. Check it and try again.");
        }
        if (ownAddress(userId, to)) throw new IllegalArgumentException("That is one of your own DeenWallet Transfer deposit addresses. Enter another wallet address.");
        auth.verifyPin(userId, b.getPin());
        final UUID entryId = hold(userId, p, "SEND", to);
        if (entryId == null) return existing(userId, p.requestId());
        return transferOut(userId, entryId, p, to, p.amount(), null);
    }

    // ---------- withdraw to mobile money ----------

    public Map<String, Object> withdraw(UUID userId, String assetId, WithdrawRequest b) {
        if (!CryptoOrderService.offrampChainIds().contains(b.getChain() == null ? "" : b.getChain().trim().toUpperCase())) {
            throw new IllegalArgumentException("Withdrawing to mobile money is not available on that network. Choose another network.");
        }
        Plan p = plan(userId, assetId, b.getChain(), b.getAmount(), b.getRequestId(), com.glr.deenwallet.settings.PlatformSettings.CFEE_WITHDRAW);
        Map<String, Object> again = existing(userId, p.requestId());
        if (again != null) return again;
        auth.verifyPin(userId, b.getPin());
        final UUID entryId = hold(userId, p, "WITHDRAW", null);
        if (entryId == null) return existing(userId, p.requestId());

        // HoneyCoin gives a one-off address; our wallet pays it. A failed payout is returned to this account's own address on the same network,
        // where it is credited again as a deposit.
        final UUID withdrawalId;
        try {
            CryptoWithdrawService.CreateRequest r = new CryptoWithdrawService.CreateRequest();
            r.setAmount(p.amount());
            r.setAsset(p.asset());
            r.setChain(p.chain());
            r.setOperator(b.getOperator());
            r.setPhone(b.getPhone());
            r.setRefundAddress(p.address());
            Map<String, Object> w = withdrawals.create(userId, r);
            withdrawalId = UUID.fromString(String.valueOf(w.get("id")));
        } catch (RuntimeException e) {
            release(entryId, "The withdrawal could not be started.");
            throw e;   // nothing was sent: the hold is released and the customer sees the reason
        }
        @SuppressWarnings("unchecked")
        List<Object[]> rows = em.createNativeQuery("SELECT deposit_address, expected_amount, crypto_amount FROM crypto_withdrawals WHERE id = :i AND user_id = :u")
                .setParameter("i", withdrawalId).setParameter("u", userId).getResultList();
        String addr = rows.isEmpty() || rows.get(0)[0] == null ? null : String.valueOf(rows.get(0)[0]);
        BigDecimal exact;
        try {
            exact = rows.isEmpty() ? null : new BigDecimal(String.valueOf(rows.get(0)[1] != null ? rows.get(0)[1] : rows.get(0)[2]).trim());
        } catch (NumberFormatException e) {
            exact = null;
        }
        if (addr == null || exact == null || exact.compareTo(p.amount()) != 0 || !CryptoOrderService.validAddress(p.chain(), addr)) {
            // HoneyCoin's answer is not what we asked for: send nothing, close both.
            withdrawals.abandon(withdrawalId, "This withdrawal could not be started. Nothing was taken. Start again.");
            release(entryId, "The withdrawal could not be started.");
            throw new IllegalStateException("We could not start this withdrawal. Nothing was taken. Please try again in a few minutes.");
        }
        tx.executeWithoutResult(st -> em.createNativeQuery("UPDATE crypto_account_entries SET withdrawal_id = :w, updated_at = now() WHERE id = :i")
                .setParameter("w", withdrawalId).setParameter("i", entryId).executeUpdate());
        return transferOut(userId, entryId, p, addr, exact, withdrawalId);
    }

    // ---------- crypto cash out ----------

    /**
     * Holds the coin and sends it to the DeenWallet treasury wallet. No fee is taken here (the conversion fee is in the rate) and the customer is not told
     * "you sent": CryptoCashOutService reads the ledger row and carries on from there.
     */
    public void cashOutSend(UUID userId, String assetId, String chain, BigDecimal amount, UUID requestId, String treasury, String pin) {
        Plan p = plan(userId, assetId, chain, amount, requestId.toString(), null);
        if (existing(userId, p.requestId()) != null) return;
        auth.verifyPin(userId, pin);
        final UUID entryId = hold(userId, p, "CASHOUT", treasury);
        if (entryId == null) return;
        transferOut(userId, entryId, p, treasury, p.amount(), null, false);
    }

    // ---------- shared steps ----------

    /** Checks everything that does not need the PIN: the service is on, the customer may use it, the coin, the network, the amount and the request id. */
    private Plan plan(UUID userId, String assetId, String chainId, BigDecimal amount, String requestIdText, String feeKey) {
        accounts.requireEnabled();
        safety.requireOpenForCustomers();
        User u = users.findById(userId).orElseThrow(() -> new IllegalArgumentException("User not found"));
        if (!u.isActive() || u.isLocked() || !u.isEmailVerified()) throw new IllegalStateException("Your account cannot use this service right now.");
        if (accounts.requiresKyc() && !kyc.isVerified(userId)) throw new IllegalStateException("Verify your identity (ID check) in Profile to use this service.");
        final String asset = CryptoAccountService.parseAsset(assetId);
        final String chain = accounts.parseChain(chainId);
        if (!accounts.accountExists(userId, asset)) throw new IllegalArgumentException("Open this account first.");
        if (amount == null || amount.signum() <= 0 || amount.scale() > 6) throw new IllegalArgumentException("Enter a valid amount.");
        if (amount.compareTo(minSend()) < 0) throw new IllegalArgumentException("The smallest amount is " + minSend().stripTrailingZeros().toPlainString() + " " + asset + ".");
        if (amount.compareTo(maxSend()) > 0) throw new IllegalArgumentException("The largest amount for one transfer is " + maxSend().stripTrailingZeros().toPlainString() + " " + asset + ".");
        final UUID requestId;
        try {
            requestId = UUID.fromString(requestIdText == null ? "" : requestIdText.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Something went wrong. Please try again.");
        }
        Object[] w = accounts.walletRow(userId, chain);
        if (w == null) throw new IllegalArgumentException("You have no " + CryptoAccountService.chainLabel(chain) + " balance. Choose a network where you have " + asset + ".");
        long micro = amount.movePointRight(6).longValueExact();
        return new Plan(asset, chain, amount, micro, requestId, UUID.fromString(String.valueOf(w[0])), String.valueOf(w[1]), String.valueOf(w[2]), feeKey == null ? 0L : CryptoAccountService.feeMicro(feeKey, micro));
    }

    /**
     * Puts the money on hold. Locks the wallet row so a second request for the same wallet waits until this one is written, then checks the balance
     * on this network and the 24 hour limit. Returns the new row id, or null when the same request id was already written by a request that ran at the same moment.
     */
    private UUID hold(UUID userId, Plan p, String kind, String to) {
        final UUID entryId = UUID.randomUUID();
        final String outcome = tx.execute(st -> {
            em.createNativeQuery("SELECT id FROM crypto_wallets WHERE id = :w FOR UPDATE").setParameter("w", p.walletId()).getResultList();
            if (count("SELECT COUNT(*) FROM crypto_account_entries WHERE user_id = :u AND request_id = :r", "u", userId, "r", p.requestId()) > 0) return "DUP";
            long balance = count("SELECT COALESCE(SUM(amount_micro), 0) FROM crypto_account_entries WHERE wallet_id = :w AND asset = :a AND status <> 'FAILED'",
                    "w", p.walletId(), "a", p.asset());
            if (balance < p.micro() + p.feeMicro()) return "BALANCE";   // the amount plus the DeenWallet fee (usual value 0)
            long day = count("SELECT COALESCE(SUM(-amount_micro), 0) FROM crypto_account_entries WHERE user_id = :u AND kind IN ('SEND', 'WITHDRAW', 'CASHOUT') "
                    + "AND status <> 'FAILED' AND created_at > now() - interval '24 hours'", "u", userId, null, null);
            if (day + p.micro() > maxDay().movePointRight(6).longValueExact()) return "DAY";
            em.createNativeQuery("INSERT INTO crypto_account_entries (id, user_id, wallet_id, asset, kind, amount_micro, provider_tx_id, to_address, request_id, status) "
                            + "VALUES (:i, :u, :w, :a, :k, :m, :pt, :to, :r, 'PENDING')")
                    .setParameter("i", entryId).setParameter("u", userId).setParameter("w", p.walletId()).setParameter("a", p.asset()).setParameter("k", kind)
                    .setParameter("m", -p.micro()).setParameter("pt", "out:" + p.requestId()).setParameter("to", to).setParameter("r", p.requestId()).executeUpdate();
            if (p.feeMicro() > 0) {
                // DeenWallet's fee: its own ledger row, written in the same transaction as the hold, and failed together with it.
                em.createNativeQuery("INSERT INTO crypto_account_entries (id, user_id, wallet_id, asset, kind, amount_micro, provider_tx_id, status) "
                                + "VALUES (:i, :u, :w, :a, :k, :m, :pt, 'SENT')")
                        .setParameter("i", UUID.randomUUID()).setParameter("u", userId).setParameter("w", p.walletId()).setParameter("a", p.asset())
                        .setParameter("k", kind + "_FEE").setParameter("m", -p.feeMicro()).setParameter("pt", "fee:" + p.requestId()).executeUpdate();
            }
            return "OK";
        });
        if ("DUP".equals(outcome)) return null;
        if ("BALANCE".equals(outcome)) {
            throw new IllegalStateException("Your " + p.asset() + " balance on " + CryptoAccountService.chainLabel(p.chain()) + " is too low for this amount" + (p.feeMicro() > 0 ? " and the fee" : "") + ".");
        }
        if ("DAY".equals(outcome)) {
            throw new IllegalStateException("This is over the limit of " + maxDay().stripTrailingZeros().toPlainString() + " USD of transfers in 24 hours. Try a smaller amount or try again later.");
        }
        return entryId;
    }

    /** Sends the held amount from the customer's wallet and records the outcome. */
    private Map<String, Object> transferOut(UUID userId, UUID entryId, Plan p, String to, BigDecimal amount, UUID withdrawalId) {
        return transferOut(userId, entryId, p, to, amount, withdrawalId, true);
    }

    private Map<String, Object> transferOut(UUID userId, UUID entryId, Plan p, String to, BigDecimal amount, UUID withdrawalId, boolean notify) {
        try {
            HoneyCoinClient.WalletTransfer t = honey.transfer(p.providerWalletId(), to, amount, p.asset(), p.chain(), "dw-xfer-" + entryId);
            tx.executeWithoutResult(st -> em.createNativeQuery("UPDATE crypto_account_entries SET status = 'SENT', provider_ref = CAST(:r AS text), chain_tx_hash = CAST(:h AS text), updated_at = now() "
                            + "WHERE id = :i AND status IN ('PENDING', 'REVIEW')")
                    .setParameter("r", clip(t.transactionId(), 120)).setParameter("h", clip(t.hash(), 140)).setParameter("i", entryId).executeUpdate());
            if (withdrawalId == null && notify) {
                tell(userId, "CRYPTO_SENT", "Crypto sent", "You sent " + CryptoAccountService.fmt(p.micro()) + " " + p.asset() + " to " + shortAddress(to) + ".", clip(t.transactionId(), 24));
            }
        } catch (HoneyCoinClient.HoneyCoinException e) {
            if (e.definite()) {
                log.warn("HoneyCoin refused a crypto transfer ({}): {}", entryId, e.getMessage());
                release(entryId, "The transfer was refused. Nothing was taken.");
                if (withdrawalId != null) withdrawals.abandon(withdrawalId, "This withdrawal could not be started. Nothing was taken. Start again.");
            } else {
                review(entryId, p, e.getMessage());
            }
        } catch (RuntimeException e) {
            review(entryId, p, e.toString());
        }
        return existing(userId, p.requestId());
    }

    private void release(UUID entryId, String reason) {
        tx.executeWithoutResult(st -> {
            int moved = em.createNativeQuery("UPDATE crypto_account_entries SET status = 'FAILED', failure_reason = :f, updated_at = now() "
                            + "WHERE id = :i AND status IN ('PENDING', 'REVIEW')")
                    .setParameter("f", reason).setParameter("i", entryId).executeUpdate();
            if (moved > 0) {
                // Nothing was sent, so DeenWallet's fee for it is released too.
                em.createNativeQuery("UPDATE crypto_account_entries SET status = 'FAILED', failure_reason = :f, updated_at = now() "
                                + "WHERE status <> 'FAILED' AND kind IN ('SEND_FEE', 'WITHDRAW_FEE') AND amount_micro < 0 "
                                + "AND provider_tx_id = 'fee:' || (SELECT CAST(m.request_id AS text) FROM crypto_account_entries m WHERE m.id = :i)")
                        .setParameter("f", reason).setParameter("i", entryId).executeUpdate();
            }
        });
    }

    /**
     * Gives fees back that should not have been kept: the fee of a withdrawal whose payout failed (HoneyCoin returns the coin), and the deposit fee
     * taken from such a returned coin. Each is a new ledger row written once (the key stops a second one).
     */
    @Scheduled(fixedDelay = 120_000, initialDelay = 150_000)
    public void giveBackFees() {
        try {
            tx.executeWithoutResult(st -> {
                em.createNativeQuery("INSERT INTO crypto_account_entries (id, user_id, wallet_id, asset, kind, amount_micro, provider_tx_id, status) "
                                + "SELECT gen_random_uuid(), f.user_id, f.wallet_id, f.asset, 'WITHDRAW_FEE', -f.amount_micro, 'fb:' || substring(f.provider_tx_id from 5), 'CREDITED' "
                                + "FROM crypto_account_entries f "
                                + "JOIN crypto_account_entries m ON m.user_id = f.user_id AND m.kind = 'WITHDRAW' AND CAST(m.request_id AS text) = substring(f.provider_tx_id from 5) "
                                + "JOIN crypto_withdrawals w ON w.id = m.withdrawal_id "
                                + "WHERE f.kind = 'WITHDRAW_FEE' AND f.amount_micro < 0 AND f.status <> 'FAILED' AND f.provider_tx_id LIKE 'fee:%' AND w.status = 'FAILED' "
                                + "ON CONFLICT (wallet_id, provider_tx_id) DO NOTHING").executeUpdate();
                em.createNativeQuery("INSERT INTO crypto_account_entries (id, user_id, wallet_id, asset, kind, amount_micro, provider_tx_id, status) "
                                + "SELECT gen_random_uuid(), f.user_id, f.wallet_id, f.asset, 'DEPOSIT_FEE', -f.amount_micro, 'dfb:' || substring(f.provider_tx_id from 6), 'CREDITED' "
                                + "FROM crypto_account_entries f "
                                + "JOIN crypto_account_entries d ON d.wallet_id = f.wallet_id AND d.kind = 'DEPOSIT' AND d.provider_tx_id = substring(f.provider_tx_id from 6) "
                                + "JOIN crypto_withdrawals w ON w.user_id = f.user_id AND w.refund_tx_id IS NOT NULL AND d.chain_tx_hash IS NOT NULL AND lower(w.refund_tx_id) = lower(d.chain_tx_hash) "
                                + "WHERE f.kind = 'DEPOSIT_FEE' AND f.amount_micro < 0 AND f.status <> 'FAILED' AND f.provider_tx_id LIKE 'dfee:%' "
                                + "ON CONFLICT (wallet_id, provider_tx_id) DO NOTHING").executeUpdate();
            });
        } catch (RuntimeException e) {
            log.warn("Could not give crypto fees back: {}", e.toString());
        }
    }

    /** The answer was lost or unclear, so the transfer may have gone out: keep the money held and tell an admin. */
    private void review(UUID entryId, Plan p, String why) {
        tx.executeWithoutResult(st -> em.createNativeQuery("UPDATE crypto_account_entries SET status = 'REVIEW', updated_at = now() WHERE id = :i AND status = 'PENDING'")
                .setParameter("i", entryId).executeUpdate());
        log.warn("A crypto transfer could not be confirmed ({}): {}", entryId, why);
        safety.alertOnce("cryptoacctreview:" + entryId, "CRYPTO_ACCOUNT_TRANSFER_REVIEW", "Crypto transfer not confirmed",
                "A " + CryptoAccountService.fmt(p.micro()) + " " + p.asset() + " transfer on " + CryptoAccountService.chainLabel(p.chain()) + " was not confirmed by HoneyCoin (entry " + entryId
                        + "). The customer's money stays on hold. It is checked against HoneyCoin automatically; if it stays on hold, check the HoneyCoin dashboard "
                        + "and set the row in crypto_account_entries to SENT or FAILED.");
    }

    // ---------- reading ----------

    private Map<String, Object> existing(UUID userId, UUID requestId) {
        @SuppressWarnings("unchecked")
        List<Object[]> rows = em.createNativeQuery("SELECT " + ENTRY_COLUMNS + " FROM crypto_account_entries e JOIN crypto_wallets w ON w.id = e.wallet_id "
                        + "WHERE e.user_id = :u AND e.request_id = :r")
                .setParameter("u", userId).setParameter("r", requestId).getResultList();
        return rows.isEmpty() ? null : view(rows.get(0));
    }

    private Map<String, Object> view(Object[] r) {
        String kind = String.valueOf(r[1]);
        String st = String.valueOf(r[2]);
        long micro = Math.abs(((Number) r[5]).longValue());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r[0]);
        m.put("kind", kind);
        m.put("status", st);
        m.put("asset", r[3]);
        m.put("chain", r[4]);
        m.put("chainName", CryptoAccountService.chainLabel(String.valueOf(r[4])));
        m.put("amount", CryptoAccountService.fmt(micro));
        m.put("fee", CryptoAccountService.fmt(r.length > 9 && r[9] != null ? ((Number) r[9]).longValue() : 0L));
        m.put("withdrawalId", r[7]);
        String phase;
        String message;
        if ("FAILED".equals(st)) {
            phase = "failed";
            message = r[8] == null ? "This could not be completed. Nothing was taken." : String.valueOf(r[8]);
        } else if ("SENT".equals(st)) {
            if ("WITHDRAW".equals(kind)) {
                phase = "processing";
                message = "Your coin was sent. HoneyCoin is paying out your leones now. This usually takes a few minutes.";
            } else {
                phase = "done";
                message = "Sent. The transfer is on its way and usually arrives within a few minutes.";
            }
        } else {
            phase = "processing";
            message = "Your transfer is being processed. The amount is on hold in your account. We will tell you when it is done.";
        }
        m.put("phase", phase);
        m.put("message", message);
        return m;
    }

    // ---------- checking transfers that are not settled ----------

    /** Every 2 minutes: a request that never reached an answer becomes REVIEW, and REVIEW rows are matched against HoneyCoin. */
    @Scheduled(fixedDelay = 120_000, initialDelay = 140_000)
    @SuppressWarnings("unchecked")
    public void checkOpen() {
        if (!honey.configured()) return;
        try {
            // The server stopped between holding the money and sending (or lost the answer): the transfer may or may not have gone out.
            List<Object> stuck = em.createNativeQuery("SELECT CAST(id AS text) FROM crypto_account_entries "
                    + "WHERE status = 'PENDING' AND kind IN ('SEND', 'WITHDRAW', 'CASHOUT') AND created_at < now() - interval '3 minutes' ORDER BY created_at LIMIT 50").getResultList();
            for (Object id : stuck) {
                Integer moved = tx.execute(st -> em.createNativeQuery("UPDATE crypto_account_entries SET status = 'REVIEW', updated_at = now() WHERE id = :i AND status = 'PENDING'")
                        .setParameter("i", UUID.fromString(String.valueOf(id))).executeUpdate());
                if (moved != null && moved > 0) {
                    safety.alertOnce("cryptoacctreview:" + id, "CRYPTO_ACCOUNT_TRANSFER_REVIEW", "Crypto transfer not confirmed",
                            "A crypto transfer (entry " + id + ") had no result after 3 minutes. The customer's money stays on hold. It is checked against HoneyCoin automatically; "
                                    + "if it stays on hold, check the HoneyCoin dashboard and set the row in crypto_account_entries to SENT or FAILED.");
                }
            }
            List<Object[]> rows = em.createNativeQuery("SELECT CAST(e.id AS text), e.kind, e.asset, e.amount_micro, e.to_address, CAST(e.withdrawal_id AS text), w.provider_wallet_id "
                    + "FROM crypto_account_entries e JOIN crypto_wallets w ON w.id = e.wallet_id WHERE e.status = 'REVIEW' ORDER BY e.created_at LIMIT 30").getResultList();
            for (Object[] r : rows) {
                try {
                    settle(r);
                } catch (RuntimeException e) {
                    log.warn("Could not check crypto transfer {}: {}", r[0], e.toString());
                }
            }
        } catch (RuntimeException e) {
            log.warn("Crypto transfer check failed: {}", e.toString());
        }
    }

    @SuppressWarnings("unchecked")
    private void settle(Object[] r) {
        final UUID id = UUID.fromString(String.valueOf(r[0]));
        final String kind = String.valueOf(r[1]);
        if ("WITHDRAW".equals(kind)) {
            if (r[5] == null) return;   // the withdrawal was never linked: an admin decides
            UUID wid = UUID.fromString(String.valueOf(r[5]));
            List<Object[]> w = em.createNativeQuery("SELECT status, deposit_tx_id FROM crypto_withdrawals WHERE id = :i").setParameter("i", wid).getResultList();
            if (w.isEmpty()) return;
            boolean arrived = "SUCCESSFUL".equals(String.valueOf(w.get(0)[0])) || (w.get(0)[1] != null && !String.valueOf(w.get(0)[1]).isBlank());
            if (arrived) markSent(id, null, w.get(0)[1] == null ? null : String.valueOf(w.get(0)[1]));   // HoneyCoin has our coin
            return;
        }
        final String asset = String.valueOf(r[2]);
        final long micro = Math.abs(((Number) r[3]).longValue());
        final String to = r[4] == null ? "" : String.valueOf(r[4]);
        final boolean evm = to.startsWith("0x");
        String foundId = null;
        String foundHash = null;
        int candidates = 0;
        for (JsonNode n : honey.walletTransactions(String.valueOf(r[6]), 50)) {
            String theirTo = HoneyCoinClient.firstText(n, "to", "recipient", "toAddress", "recipientAddress", "destination");
            if (theirTo == null || !(evm ? theirTo.equalsIgnoreCase(to) : theirTo.equals(to))) continue;
            if (!asset.equals(CryptoAccountService.tokenOf(n))) continue;
            String amountText = HoneyCoinClient.firstText(n, "amount", "value");
            try {
                if (amountText == null || new BigDecimal(amountText.trim()).compareTo(BigDecimal.valueOf(micro, 6)) != 0) continue;
            } catch (NumberFormatException e) {
                continue;
            }
            String tid = HoneyCoinClient.firstText(n, "transactionId", "id", "txId");
            String hash = HoneyCoinClient.firstText(n, "transactionHash", "txHash", "hash", "chainTxId");
            if (claimed(tid) || claimed(hash)) continue;   // already belongs to another transfer
            candidates++;
            foundId = tid;
            foundHash = hash;
        }
        if (candidates == 1) markSent(id, foundId, foundHash);   // exactly one unclaimed match: this is it
    }

    private boolean claimed(String ref) {
        if (ref == null) return false;
        return count("SELECT COUNT(*) FROM crypto_account_entries WHERE provider_ref = :a OR chain_tx_hash = :a", "a", ref, null, null) > 0;
    }

    private void markSent(UUID id, String ref, String hash) {
        tx.executeWithoutResult(st -> em.createNativeQuery("UPDATE crypto_account_entries SET status = 'SENT', provider_ref = COALESCE(CAST(:r AS text), provider_ref), "
                        + "chain_tx_hash = COALESCE(CAST(:h AS text), chain_tx_hash), updated_at = now() WHERE id = :i AND status = 'REVIEW'")
                .setParameter("r", clip(ref, 120)).setParameter("h", clip(hash, 140)).setParameter("i", id).executeUpdate());
    }

    // ---------- helpers ----------

    private boolean ownAddress(UUID userId, String address) {
        return count("SELECT COUNT(*) FROM crypto_wallets WHERE user_id = :u AND lower(address) = lower(:a)", "u", userId, "a", address) > 0;
    }

    private void tell(UUID userId, String type, String title, String msg, String ref) {
        try {
            notifications.create(userId, type, title, msg, null, ref);
            push.sendToUser(userId, title, msg, Map.of("type", type));
        } catch (RuntimeException e) {
            log.warn("Could not notify {} about a crypto transfer: {}", userId, e.toString());
        }
    }

    private long count(String sql, String n1, Object v1, String n2, Object v2) {
        var q = em.createNativeQuery(sql).setParameter(n1, v1);
        if (n2 != null) q.setParameter(n2, v2);
        return ((Number) q.getSingleResult()).longValue();
    }

    private static String shortAddress(String a) {
        return a == null || a.length() <= 14 ? a : a.substring(0, 6) + "..." + a.substring(a.length() - 4);
    }

    private static String clip(String s, int max) { return s == null ? null : (s.length() <= max ? s : s.substring(0, max)); }
}
