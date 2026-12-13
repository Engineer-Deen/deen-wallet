package com.glr.deenwallet.crypto;

import com.glr.deenwallet.monime.CreateInternalTransferRequest;
import com.glr.deenwallet.monime.InternalTransferResult;
import com.glr.deenwallet.monime.Money;
import com.glr.deenwallet.monime.MonimeClient;
import com.glr.deenwallet.monime.MonimeProperties;
import com.glr.deenwallet.notification.NotificationService;
import com.glr.deenwallet.notification.PushNotificationService;
import com.glr.deenwallet.safety.MoneySafetyService;
import com.glr.deenwallet.settings.PlatformSettings;
import com.glr.deenwallet.userwallet.UserWalletService;
import com.glr.deenwallet.wallet.CashOutService;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Crypto cash out: a customer turns USDT or USDC from their crypto account into cash paid by a DeenWallet agent.
 *
 * Each step is written down before the next one starts, so a restart or an error at any point is picked up again by the job below
 * and nothing is lost or done twice:
 *   NEW      the request is saved (the coin is held and sent to the DeenWallet treasury wallet right after);
 *   SENT     HoneyCoin took the coin; the same amount of leones is now moved from the MAIN account to the wallet account;
 *   FUNDING  that move was sent to Monime and is waiting to be confirmed;
 *   CREDITED the leones are in the customer's balance (so the wallet account always covers every balance);
 *   DONE     the normal cash out code was made from that balance.
 * FAILED means the coin was never sent (the hold was released). REVIEW means a person must look (an alert is sent).
 * The leones are only ever taken from FREE money in the main account, and the rate is the one a super admin sets in Fees &amp; Limits.
 */
@Service
public class CryptoCashOutService {

    private static final Logger log = LoggerFactory.getLogger(CryptoCashOutService.class);
    private static final String CUR = "SLE";

    @PersistenceContext
    private EntityManager em;

    private final TransactionTemplate tx;
    private final HoneyCoinClient honey;
    private final CryptoAccountService accounts;
    private final CryptoAccountTransferService transfers;
    private final CashOutService cashOut;
    private final UserWalletService customerWallet;
    private final WalletService walletService;
    private final MonimeClient client;
    private final MonimeProperties props;
    private final MoneySafetyService safety;
    private final NotificationService notifications;
    private final PushNotificationService push;
    private final ReentrantLock lock = new ReentrantLock();

    public CryptoCashOutService(TransactionTemplate tx, HoneyCoinClient honey, CryptoAccountService accounts, CryptoAccountTransferService transfers,
                                CashOutService cashOut, UserWalletService customerWallet, WalletService walletService, MonimeClient client,
                                MonimeProperties props, MoneySafetyService safety, NotificationService notifications, PushNotificationService push) {
        this.tx = tx;
        this.honey = honey;
        this.accounts = accounts;
        this.transfers = transfers;
        this.cashOut = cashOut;
        this.customerWallet = customerWallet;
        this.walletService = walletService;
        this.client = client;
        this.props = props;
        this.safety = safety;
        this.notifications = notifications;
        this.push = push;
    }

    public static class StartRequest {
        private String chain;
        private BigDecimal amount;
        private Long cashMinor;
        private String pin;
        private String requestId;
        public String getChain() { return chain; }
        public void setChain(String v) { this.chain = v; }
        public BigDecimal getAmount() { return amount; }
        public void setAmount(BigDecimal v) { this.amount = v; }
        public Long getCashMinor() { return cashMinor; }
        public void setCashMinor(Long v) { this.cashMinor = v; }
        public String getPin() { return pin; }
        public void setPin(String v) { this.pin = v; }
        public String getRequestId() { return requestId; }
        public void setRequestId(String v) { this.requestId = v; }
    }

    /** What a quote worked out, all in minor units of leones. */
    record Quote(BigDecimal amount, BigDecimal rate, BigDecimal feePct, long grossMinor, long convFeeMinor, long valueMinor,
                 long cashMinor, long cashFeeMinor, long creditMinor) { }

    // ---------- what the app shows

    public Map<String, Object> config(UUID userId) {
        Map<String, Object> m = new LinkedHashMap<>();
        BigDecimal rate = PlatformSettings.get(PlatformSettings.CCO_RATE);
        boolean on = rate.signum() > 0 && customerWallet.canSpend() && honey.configured() && !safety.isFrozen();
        m.put("enabled", on);
        m.put("rate", rate.stripTrailingZeros().toPlainString());
        m.put("feePercent", PlatformSettings.get(PlatformSettings.CCO_FEE).stripTrailingZeros().toPlainString());
        m.put("minUsd", PlatformSettings.get(PlatformSettings.CCO_MIN).stripTrailingZeros().toPlainString());
        m.put("maxUsd", PlatformSettings.get(PlatformSettings.CCO_MAX).stripTrailingZeros().toPlainString());
        m.put("agentFeePercent", PlatformSettings.get(PlatformSettings.CASHOUT_FEE).stripTrailingZeros().toPlainString());
        m.put("minCashMinor", PlatformSettings.minor(PlatformSettings.CASHOUT_MIN));
        m.put("maxCashMinor", PlatformSettings.minor(PlatformSettings.CASHOUT_MAX));
        return m;
    }

    /** The numbers for an amount of coins. Throws a message the customer can read when the amount cannot be used. */
    Quote quote(BigDecimal amount) {
        BigDecimal rate = PlatformSettings.get(PlatformSettings.CCO_RATE);
        if (rate.signum() <= 0) throw new IllegalStateException("Crypto cash out is not available right now. Please try again later.");
        if (amount == null || amount.signum() <= 0 || amount.scale() > 6) throw new IllegalArgumentException("Enter a valid amount.");
        BigDecimal min = PlatformSettings.get(PlatformSettings.CCO_MIN), max = PlatformSettings.get(PlatformSettings.CCO_MAX);
        if (amount.compareTo(min) < 0) throw new IllegalArgumentException("The smallest amount is " + min.stripTrailingZeros().toPlainString() + ".");
        if (amount.compareTo(max) > 0) throw new IllegalArgumentException("The largest amount for one cash out is " + max.stripTrailingZeros().toPlainString() + ".");
        BigDecimal feePct = PlatformSettings.get(PlatformSettings.CCO_FEE);
        long gross = amount.multiply(rate).movePointRight(2).setScale(0, RoundingMode.DOWN).longValueExact();
        long conv = BigDecimal.valueOf(gross).multiply(feePct.movePointLeft(2)).setScale(0, RoundingMode.HALF_UP).longValueExact();
        long value = gross - conv;
        BigDecimal agentFee = PlatformSettings.fraction(PlatformSettings.CASHOUT_FEE);
        long cash = new BigDecimal(value).divide(BigDecimal.ONE.add(agentFee), 0, RoundingMode.DOWN).longValueExact();
        while (cash > 0 && cash + CashOutService.feeOf(cash, agentFee) > value) cash--;
        while (cash + 1 + CashOutService.feeOf(cash + 1, agentFee) <= value) cash++;
        long minCash = PlatformSettings.minor(PlatformSettings.CASHOUT_MIN), maxCash = PlatformSettings.minor(PlatformSettings.CASHOUT_MAX);
        if (cash < minCash) throw new IllegalArgumentException("This amount is too small. The smallest cash is SLE " + BigDecimal.valueOf(minCash, 2).toPlainString() + ".");
        if (cash > maxCash) throw new IllegalArgumentException("This amount is too large. The largest cash for one request is SLE " + BigDecimal.valueOf(maxCash, 2).toPlainString() + ".");
        long fee = CashOutService.feeOf(cash, agentFee);
        return new Quote(amount, rate, feePct, gross, conv, value, cash, fee, cash + fee);
    }

    public Map<String, Object> quoteView(UUID userId, String amountText) {
        BigDecimal amount;
        try {
            amount = new BigDecimal(amountText == null ? "" : amountText.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Enter a valid amount.");
        }
        Quote q = quote(amount);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("rate", q.rate().stripTrailingZeros().toPlainString());
        m.put("feePercent", q.feePct().stripTrailingZeros().toPlainString());
        m.put("grossMinor", q.grossMinor());
        m.put("conversionFeeMinor", q.convFeeMinor());
        m.put("valueMinor", q.valueMinor());
        m.put("cashMinor", q.cashMinor());
        m.put("cashFeeMinor", q.cashFeeMinor());
        m.put("creditMinor", q.creditMinor());
        return m;
    }

    // ---------- starting

    public Map<String, Object> start(UUID userId, String assetId, StartRequest b) {
        final String asset = CryptoAccountService.parseAsset(assetId);
        final String chain = accounts.parseChain(b.getChain());
        accounts.requireEnabled();
        safety.requireOpenForCustomers();
        if (!Boolean.TRUE.equals(config(userId).get("enabled"))) throw new IllegalStateException("Crypto cash out is not available right now. Please try again later.");
        final UUID requestId;
        try {
            requestId = UUID.fromString(b.getRequestId() == null ? "" : b.getRequestId().trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Something went wrong. Please try again.");
        }
        Map<String, Object> again = view(userId, requestId);
        if (again != null) return again;
        final Quote q = quote(b.getAmount());
        if (b.getCashMinor() == null || b.getCashMinor() != q.cashMinor()) {
            throw new IllegalStateException("The rate or the fee changed. Please check the new amount and try again.");
        }
        if (cashOut.config(userId).open() != null) throw new IllegalArgumentException("You already have an open cash out. Collect it or cancel it first.");
        final long micro = q.amount().movePointRight(6).longValueExact();
        final String treasury = treasuryAddress(chain);

        // Free money in the main account must cover this and everything already promised to other cash outs.
        final Long free = walletService.mainFreeMinor();
        if (free == null) throw new IllegalStateException("Crypto cash out is not available right now. Please try again later.");
        final UUID id = UUID.randomUUID();
        String outcome = tx.execute(st -> {
            em.createNativeQuery("SELECT CAST(pg_advisory_xact_lock(778801) AS text)").getSingleResult();
            long reserved = ((Number) em.createNativeQuery("SELECT COALESCE(SUM(credit_minor), 0) FROM crypto_cashouts WHERE status IN ('NEW', 'SENT', 'FUNDING')").getSingleResult()).longValue();
            if (free - reserved < q.creditMinor()) return "SHORT";
            int n = em.createNativeQuery("INSERT INTO crypto_cashouts (id, user_id, request_id, asset, chain, crypto_micro, rate, fee_pct, value_minor, cash_minor, cashfee_minor, credit_minor) "
                            + "VALUES (:id, :u, :r, :a, :c, :m, :rate, :fp, :v, :cash, :cf, :cr) ON CONFLICT (user_id, request_id) DO NOTHING")
                    .setParameter("id", id).setParameter("u", userId).setParameter("r", requestId).setParameter("a", asset).setParameter("c", chain)
                    .setParameter("m", micro).setParameter("rate", q.rate()).setParameter("fp", q.feePct()).setParameter("v", q.valueMinor())
                    .setParameter("cash", q.cashMinor()).setParameter("cf", q.cashFeeMinor()).setParameter("cr", q.creditMinor()).executeUpdate();
            return n == 0 ? "DUP" : "OK";
        });
        if ("SHORT".equals(outcome)) {
            safety.alertDaily("cashout-main-short", "CRYPTO_CASHOUT_SHORT", "Crypto cash out needs money in Main",
                    "A customer tried a crypto cash out of SLE " + BigDecimal.valueOf(q.creditMinor(), 2).toPlainString()
                            + " but the main account has no free money for it. Add money to the main account.");
            throw new IllegalStateException("Crypto cash out is not available right now. Please try again later.");
        }
        if ("DUP".equals(outcome)) return view(userId, requestId);
        try {
            transfers.cashOutSend(userId, asset, chain, q.amount(), requestId, treasury, b.getPin());
        } catch (RuntimeException e) {
            // Nothing left the customer's account when no ledger row was written: forget the request. Otherwise the job finishes or fails it.
            tx.executeWithoutResult(st -> em.createNativeQuery("DELETE FROM crypto_cashouts WHERE id = :id AND status = 'NEW' AND NOT EXISTS "
                    + "(SELECT 1 FROM crypto_account_entries e WHERE e.user_id = :u AND e.request_id = :r)")
                    .setParameter("id", id).setParameter("u", userId).setParameter("r", requestId).executeUpdate());
            throw e;
        }
        advance(id);
        return view(userId, requestId);
    }

    // ---------- the treasury wallet (one per network, made the first time it is needed)

    private String treasuryAddress(String chain) {
        String found = findTreasury(chain);
        if (found != null) return found;
        HoneyCoinClient.WalletAddress w = honey.createWallet(chain);
        tx.executeWithoutResult(st -> em.createNativeQuery("INSERT INTO crypto_treasury (chain, provider_wallet_id, address) VALUES (:c, :w, :a) ON CONFLICT (chain) DO NOTHING")
                .setParameter("c", chain).setParameter("w", w.walletId()).setParameter("a", w.address()).executeUpdate());
        found = findTreasury(chain);
        if (found == null) throw new IllegalStateException("Crypto cash out is not available right now. Please try again later.");
        return found;
    }

    private String findTreasury(String chain) {
        @SuppressWarnings("unchecked")
        List<Object> r = em.createNativeQuery("SELECT address FROM crypto_treasury WHERE chain = :c").setParameter("c", chain).getResultList();
        return r.isEmpty() ? null : String.valueOf(r.get(0));
    }

    // ---------- reading

    /** The customer's view of one cash out, or null when it is not theirs or does not exist. */
    public Map<String, Object> view(UUID userId, UUID requestId) {
        @SuppressWarnings("unchecked")
        List<Object[]> rows = em.createNativeQuery("SELECT CAST(id AS text), status, asset, crypto_micro, cash_minor, cashfee_minor, failure_reason, CAST(cashout_id AS text), "
                        + "(SELECT e.status FROM crypto_account_entries e WHERE e.user_id = c.user_id AND e.request_id = c.request_id), CAST(request_id AS text) "
                        + "FROM crypto_cashouts c WHERE user_id = :u AND request_id = :r")
                .setParameter("u", userId).setParameter("r", requestId).getResultList();
        return rows.isEmpty() ? null : viewOf(rows.get(0));
    }

    public Map<String, Object> viewById(UUID userId, UUID id) {
        @SuppressWarnings("unchecked")
        List<Object[]> rows = em.createNativeQuery("SELECT CAST(id AS text), status, asset, crypto_micro, cash_minor, cashfee_minor, failure_reason, CAST(cashout_id AS text), "
                        + "(SELECT e.status FROM crypto_account_entries e WHERE e.user_id = c.user_id AND e.request_id = c.request_id), CAST(request_id AS text) "
                        + "FROM crypto_cashouts c WHERE user_id = :u AND id = :i")
                .setParameter("u", userId).setParameter("i", id).getResultList();
        if (rows.isEmpty()) throw new IllegalArgumentException("Not found.");
        return viewOf(rows.get(0));
    }

    private Map<String, Object> viewOf(Object[] r) {
        String st = String.valueOf(r[1]);
        String entry = r[8] == null ? "" : String.valueOf(r[8]);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r[0]);
        m.put("requestId", r[9]);
        m.put("status", st);
        m.put("asset", r[2]);
        m.put("amount", CryptoAccountService.fmt(((Number) r[3]).longValue()));
        m.put("cashMinor", ((Number) r[4]).longValue());
        m.put("cashFeeMinor", ((Number) r[5]).longValue());
        String phase, message;
        if ("DONE".equals(st)) {
            phase = "done";
            message = "Your cash out code is ready. Show it to a DeenWallet agent.";
            @SuppressWarnings("unchecked")
            List<Object[]> o = r[7] == null ? List.of() : em.createNativeQuery("SELECT code, status, expires_at FROM wallet_cashouts WHERE id = :i")
                    .setParameter("i", UUID.fromString(String.valueOf(r[7]))).getResultList();
            if (!o.isEmpty()) {
                m.put("code", o.get(0)[0]);
                m.put("codeStatus", o.get(0)[1]);
                m.put("expiresAt", String.valueOf(o.get(0)[2]));
            }
        } else if ("DONE_WALLET".equals(st)) {
            phase = "done";
            message = "Your leones are in your balance. Open Cash Out in your wallet to get your code.";
        } else if ("FAILED".equals(st) || "FAILED".equals(entry) && "NEW".equals(st)) {
            phase = "failed";
            message = r[6] == null ? "This could not be completed. Nothing was taken." : String.valueOf(r[6]);
        } else if ("REVIEW".equals(st)) {
            phase = "review";
            message = "This is taking longer than usual. Your coin is safe and we are checking it. You will get a notification when it is done.";
        } else {
            phase = "processing";
            message = "Your coin was received. Your cash out code will be ready in a moment.";
        }
        m.put("phase", phase);
        m.put("message", message);
        return m;
    }

    // ---------- the job

    @Scheduled(fixedDelay = 15_000, initialDelay = 60_000)
    public void tick() {
        if (!lock.tryLock()) return;
        try {
            @SuppressWarnings("unchecked")
            List<Object> ids = em.createNativeQuery("SELECT CAST(id AS text) FROM crypto_cashouts WHERE status IN ('NEW', 'SENT', 'FUNDING', 'CREDITED') ORDER BY created_at LIMIT 25").getResultList();
            for (Object id : ids) {
                try {
                    advance(UUID.fromString(String.valueOf(id)));
                } catch (RuntimeException e) {
                    log.warn("Crypto cash out {} could not move on: {}", id, e.toString());
                }
            }
        } finally {
            lock.unlock();
        }
    }

    /** Moves one cash out as far as it can go right now. Safe to call again at any time. */
    void advance(UUID id) {
        for (int i = 0; i < 4; i++) {
            @SuppressWarnings("unchecked")
            List<Object[]> rows = em.createNativeQuery("SELECT status, CAST(user_id AS text), CAST(request_id AS text), credit_minor, cash_minor, monime_transfer_id, attempts, "
                            + "(SELECT e.status FROM crypto_account_entries e WHERE e.user_id = c.user_id AND e.request_id = c.request_id), (SELECT e.failure_reason FROM crypto_account_entries e WHERE e.user_id = c.user_id AND e.request_id = c.request_id) "
                            + "FROM crypto_cashouts c WHERE id = :i").setParameter("i", id).getResultList();
            if (rows.isEmpty()) return;
            Object[] r = rows.get(0);
            String st = String.valueOf(r[0]);
            UUID userId = UUID.fromString(String.valueOf(r[1]));
            long credit = ((Number) r[3]).longValue(), cash = ((Number) r[4]).longValue();
            String next;
            switch (st) {
                case "NEW" -> next = afterCoin(id, r[7] == null ? "" : String.valueOf(r[7]), r[8] == null ? null : String.valueOf(r[8]));
                case "SENT" -> next = fund(id, credit);
                case "FUNDING" -> next = checkFunding(id, userId, credit, String.valueOf(r[5]));
                case "CREDITED" -> next = makeCode(id, userId, String.valueOf(r[2]), cash, ((Number) r[6]).intValue());
                default -> next = st;
            }
            if (next == null || next.equals(st)) return;
        }
    }

    private String afterCoin(UUID id, String entryStatus, String entryReason) {
        if ("SENT".equals(entryStatus)) {
            move(id, "NEW", "SENT", null);
            return "SENT";
        }
        if ("FAILED".equals(entryStatus)) {
            move(id, "NEW", "FAILED", entryReason == null ? "The transfer was refused. Nothing was taken." : entryReason);
            return "FAILED";
        }
        return "NEW";   // still being sent, or waiting for a person to look at it
    }

    private String fund(UUID id, long credit) {
        if (safety.isFrozen()) return "SENT";
        String src = clean(props.defaultFinancialAccountId()), dst = clean(props.walletFinancialAccountId());
        if (src.isEmpty() || dst.isEmpty() || src.equals(dst)) {
            safety.alertDaily("cashout-accounts", "CRYPTO_CASHOUT_REVIEW", "Crypto cash out cannot be funded",
                    "A customer's coin was received but the main and wallet accounts are not both set up on the server, so the leones cannot be moved.");
            return "SENT";
        }
        bump(id);
        try {
            InternalTransferResult t = client.createInternalTransfer(
                    CreateInternalTransferRequest.of(new Money(CUR, credit), src, dst, "DeenWallet Transfer crypto cash out " + id), "ccfund-" + id);
            if (t == null || t.id() == null || t.id().isBlank()) return "SENT";   // no id: try again with the same key
            tx.executeWithoutResult(st -> em.createNativeQuery("UPDATE crypto_cashouts SET status = 'FUNDING', monime_transfer_id = :m, updated_at = now() WHERE id = :i AND status = 'SENT'")
                    .setParameter("m", t.id()).setParameter("i", id).executeUpdate());
            return "FUNDING";
        } catch (ResourceAccessException e) {
            return "SENT";
        } catch (RestClientResponseException e) {
            int s = e.getStatusCode().value();
            if (s == 429 || s == 408 || s == 409 || s >= 500) return "SENT";
            review(id, "The payment provider refused to move the leones (HTTP " + s + ").");
            return "REVIEW";
        }
    }

    private String checkFunding(UUID id, UUID userId, long credit, String transferId) {
        InternalTransferResult t = client.getInternalTransfer(transferId);
        if (t == null) return "FUNDING";
        String s = t.status() == null ? "" : t.status();
        if ("completed".equalsIgnoreCase(s)) {
            final String note = "Crypto cash out";
            Boolean ok = tx.execute(st -> {
                customerWallet.creditFromCrypto(userId, id, credit, note);
                return em.createNativeQuery("UPDATE crypto_cashouts SET status = 'CREDITED', attempts = 0, updated_at = now() WHERE id = :i AND status = 'FUNDING'")
                        .setParameter("i", id).executeUpdate() > 0;
            });
            return Boolean.TRUE.equals(ok) ? "CREDITED" : "FUNDING";
        }
        if ("failed".equalsIgnoreCase(s)) {
            String why = t.failureDetail() != null && t.failureDetail().message() != null ? t.failureDetail().message() : "The payment provider could not move the leones.";
            review(id, why.length() > 450 ? why.substring(0, 450) : why);
            return "REVIEW";
        }
        return "FUNDING";
    }

    private String makeCode(UUID id, UUID userId, String requestId, long cash, int attempts) {
        try {
            CashOutService.Open open = cashOut.request(userId, BigDecimal.valueOf(cash, 2), "cc-" + id);
            tx.executeWithoutResult(st -> em.createNativeQuery("UPDATE crypto_cashouts SET status = 'DONE', cashout_id = CAST(:c AS uuid), updated_at = now() WHERE id = :i AND status = 'CREDITED'")
                    .setParameter("c", String.valueOf(open.id())).setParameter("i", id).executeUpdate());
            tell(userId, "CRYPTO_CASHOUT", "Your cash out code is ready", "Your crypto cash out of SLE " + BigDecimal.valueOf(cash, 2).toPlainString()
                    + " is ready. Open Cash Out and show your code to a DeenWallet agent.");
            return "DONE";
        } catch (RuntimeException e) {
            bump(id);
            if (attempts >= 8) {
                move(id, "CREDITED", "DONE_WALLET", null);
                tell(userId, "CRYPTO_CASHOUT", "Your leones are in your balance", "Your crypto was changed to SLE " + BigDecimal.valueOf(cash, 2).toPlainString()
                        + " and added to your balance. Open Cash Out in your wallet to get your code.");
                return "DONE_WALLET";
            }
            return "CREDITED";
        }
    }

    // ---------- small helpers

    private void move(UUID id, String from, String to, String reason) {
        tx.executeWithoutResult(st -> em.createNativeQuery("UPDATE crypto_cashouts SET status = :t, failure_reason = CAST(:r AS text), updated_at = now() WHERE id = :i AND status = :f")
                .setParameter("t", to).setParameter("r", reason).setParameter("i", id).setParameter("f", from).executeUpdate());
    }

    private void bump(UUID id) {
        tx.executeWithoutResult(st -> em.createNativeQuery("UPDATE crypto_cashouts SET attempts = attempts + 1, updated_at = now() WHERE id = :i").setParameter("i", id).executeUpdate());
    }

    private void review(UUID id, String reason) {
        tx.executeWithoutResult(st -> em.createNativeQuery("UPDATE crypto_cashouts SET status = 'REVIEW', failure_reason = :r, updated_at = now() WHERE id = :i AND status IN ('SENT', 'FUNDING')")
                .setParameter("r", reason).setParameter("i", id).executeUpdate());
        safety.alertOnce("cashout-review:" + id, "CRYPTO_CASHOUT_REVIEW", "Crypto cash out needs a check",
                "A customer's coin was received but moving the leones to their balance did not work (cash out " + id + "). " + reason
                        + " The customer has been told it is being checked.");
    }

    private void tell(UUID userId, String type, String title, String msg) {
        try {
            notifications.create(userId, type, title, msg, null, null);
            push.sendToUser(userId, title, msg, Map.of("type", type));
        } catch (RuntimeException e) {
            log.warn("Could not notify {} about a crypto cash out: {}", userId, e.toString());
        }
    }

    private static String clean(String s) {
        return s == null ? "" : s.trim();
    }
}
