package com.glr.deenwallet.userwallet;

import com.glr.deenwallet.monime.CreateInternalTransferRequest;
import com.glr.deenwallet.monime.InternalTransferResult;
import com.glr.deenwallet.monime.Money;
import com.glr.deenwallet.monime.MonimeClient;
import com.glr.deenwallet.monime.MonimeProperties;
import com.glr.deenwallet.safety.MoneySafetyService;
import com.glr.deenwallet.wallet.WalletMonimeApi;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientResponseException;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Keeps the DeenWallet provider account for customers' money only. Whatever DeenWallet Transfer earns from a wallet movement
 * (the fee of adding money, of paying a phone or bank from the balance, of a payment link) goes to the MAIN account, and the money of a
 * WAEC pin bought from the balance goes to the WAEC account. The money of a transfer abroad also goes to the MAIN account.
 *
 * How it stays safe: the amount to move is WRITTEN (one row, unique reference) in the same database transaction as the event that earned it,
 * so it can never be lost or counted twice. Sending is done right after, in the background, with a fixed idempotency key, and a retry job
 * finishes anything that was not confirmed. A sweep is never sent if it would leave the wallet account with less than all customer balances.
 */
@Slf4j
@Service
public class WalletSweepService {

    public static final String MAIN = "MAIN";
    public static final String WAEC = "WAEC";
    /** The account a move leaves: the customers' wallet account (default) or the agents account. */
    public static final String FROM_WALLET = "WALLET";
    public static final String FROM_AGENT = "AGENT";
    private static final String CUR = "SLE";
    /** A fee move may be at most this many minor units (5 = SLE 0.05) above what is really spare; the cents come from provider rounding. */
    private static final long ROUNDING_TOLERANCE_MINOR = 5L;

    private static final ExecutorService POOL = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "wallet-sweep");
        t.setDaemon(true);
        return t;
    });

    @PersistenceContext
    private EntityManager em;

    private final TransactionTemplate tx;
    private final MonimeClient client;
    private final MonimeProperties props;
    private final WalletMonimeApi api;
    private final MoneySafetyService safety;
    private final ReentrantLock sendLock = new ReentrantLock();

    public WalletSweepService(TransactionTemplate tx, MonimeClient client, MonimeProperties props, WalletMonimeApi api, MoneySafetyService safety) {
        this.tx = tx;
        this.client = client;
        this.props = props;
        this.api = api;
        this.safety = safety;
    }

    // Writing the amount (inside the caller's transaction)
    /**
     * Records that amountMinor must move from the wallet account to the MAIN or WAEC account. It must be called inside the database transaction
     * of the event that earned it. The same ref twice does nothing, so a repeated event never moves money twice.
     */
    public void accrue(String ref, String to, long amountMinor, String note) {
        accrueFrom(ref, FROM_WALLET, to, amountMinor, note);
    }

    /** Same, for a move that leaves the given account (FROM_WALLET or FROM_AGENT). */
    public void accrueFrom(String ref, String from, String to, long amountMinor, String note) {
        if (amountMinor <= 0) return;
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            insert(ref, from, to, amountMinor, note);
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    kick();
                }
            });
        } else {
            tx.executeWithoutResult(st -> insert(ref, from, to, amountMinor, note));
            kick();
        }
    }

    private void insert(String ref, String from, String to, long amountMinor, String note) {
        em.createNativeQuery("INSERT INTO wallet_sweeps (id, ref, from_account, to_account, amount_minor, note) VALUES (:id, :ref, :from, :to, :a, :n) "
                        + "ON CONFLICT (ref) DO NOTHING")
                .setParameter("id", UUID.randomUUID())
                .setParameter("ref", ref)
                .setParameter("from", FROM_AGENT.equals(from) ? FROM_AGENT : FROM_WALLET)
                .setParameter("to", WAEC.equals(to) ? WAEC : MAIN)
                .setParameter("a", amountMinor)
                .setParameter("n", note == null ? "" : (note.length() > 200 ? note.substring(0, 200) : note))
                .executeUpdate();
    }

    private void kick() {
        try {
            POOL.execute(() -> {
                try {
                    sendDue();
                } catch (RuntimeException e) {
                    log.warn("Wallet sweep could not run: {}", e.toString());
                }
            });
        } catch (RuntimeException e) {
            log.debug("Wallet sweep could not be queued: {}", e.toString());
        }
    }

    // Sending
    /** The scheduled catch-up: sends what is waiting and checks what Monime has not confirmed yet. */
    public void tick() {
        sendDue();
        reconcileOpen();
    }

    /** Sends every waiting sweep (oldest first). Safe to call at any time and from several places. */
    public void sendDue() {
        if (!sendLock.tryLock()) return;
        try {
            @SuppressWarnings("unchecked")
            List<Object> ids = em.createNativeQuery("SELECT id FROM wallet_sweeps WHERE status = 'PENDING' AND monime_transfer_id IS NULL "
                    + "ORDER BY created_at LIMIT 25").getResultList();
            for (Object o : ids) {
                try {
                    sendOne(UUID.fromString(String.valueOf(o)));
                } catch (RuntimeException e) {
                    log.warn("Wallet sweep {} could not be sent: {}", o, e.toString());
                }
            }
        } finally {
            sendLock.unlock();
        }
    }

    private void sendOne(UUID id) {
        @SuppressWarnings("unchecked")
        List<Object[]> rows = em.createNativeQuery(
                "SELECT status, to_account, amount_minor, monime_transfer_id, attempts, ref, from_account FROM wallet_sweeps WHERE id = :id")
                .setParameter("id", id).getResultList();
        if (rows.isEmpty()) return;
        Object[] r = rows.get(0);
        if (!"PENDING".equals(r[0]) || r[3] != null) return;
        if (safety.isFrozen()) return;   // frozen: stays PENDING and goes out after a super admin resumes

        final boolean fromAgents = FROM_AGENT.equals(r[6]);
        final String src = clean(fromAgents ? props.agentFinancialAccountId() : props.walletFinancialAccountId());
        final String main = clean(props.defaultFinancialAccountId());
        final String waec = clean(props.waecFinancialAccountId());
        final String dst = WAEC.equals(r[1]) ? waec : main;   // WAEC money only ever goes to the WAEC account
        long amount = ((Number) r[2]).longValue();
        final String ref = String.valueOf(r[5]);
        if (src.isEmpty() || dst.isEmpty()) {
            log.warn("Wallet sweep {} waits: an account is not set up on the server", ref);
            if (WAEC.equals(r[1]) && waec.isEmpty()) {
                safety.alertOnce("sweep-waec-unset:" + java.time.LocalDate.now(), "WALLET_SWEEP_WAITING", "WAEC account is not set up",
                        "WAEC pin money is waiting in the wallet account because MONIME_WAEC_FINANCIAL_ACCOUNT_ID is empty on the server. Set it and restart; it is then moved on its own.");
            }
            return;
        }
        if (src.equals(dst)) {   // nothing to move
            finish(id, "COMPLETED", null);
            return;
        }

        // Never take money that belongs to customers: after the move the account must still cover every balance.
        long balance;
        try {
            balance = api.balanceOfAccount(src, true);
        } catch (RuntimeException e) {
            log.warn("Wallet sweep {} waits: the wallet account balance could not be read ({})", ref, e.getMessage());
            return;
        }
        // What the source account must keep: every customer's balance, or (agents account) every agent's wallet balance.
        Number owed = (Number) em.createNativeQuery(fromAgents
                ? "SELECT COALESCE(SUM(w.balance_value), 0) FROM admin_wallets w JOIN users u ON u.id = w.user_id WHERE u.role = 'AGENT'"
                : "SELECT COALESCE((SELECT SUM(balance_minor) FROM customer_wallets), 0) + COALESCE((SELECT SUM(balance_minor) FROM business_accounts), 0)").getSingleResult();
        // The provider rounds each of its charges on its own, so over many movements a fee can end up a few cents above what is really spare.
        // Customers' money is never touched: the move is sent for what is truly spare (and only when it is at most a few cents short);
        // the difference is written in short_minor. Anything bigger waits and is reported.
        final long spare = balance - owed.longValue();
        if (spare > 0 && spare < amount && amount - spare <= ROUNDING_TOLERANCE_MINOR) {
            final long gap = amount - spare;
            final long reduced = spare;
            Integer changed = tx.execute(st -> em.createNativeQuery("UPDATE wallet_sweeps SET amount_minor = :a, short_minor = :g, updated_at = now() "
                            + "WHERE id = :id AND status = 'PENDING' AND monime_transfer_id IS NULL")
                    .setParameter("a", reduced).setParameter("g", gap).setParameter("id", id).executeUpdate());
            if (changed != null && changed > 0) {
                log.info("Wallet sweep {}: sent for {} instead of {} (provider rounding, {} short)", ref, reduced, amount, gap);
                amount = reduced;
            }
        }
        if (balance - amount < owed.longValue()) {
            int tries = ((Number) r[4]).intValue();
            tx.executeWithoutResult(st -> em.createNativeQuery("UPDATE wallet_sweeps SET attempts = attempts + 1, updated_at = now() WHERE id = :id")
                    .setParameter("id", id).executeUpdate());
            if (tries >= 20) {
                safety.alertDaily("sweep-guard", "WALLET_SWEEP_WAITING", "Wallet fees are waiting",
                        "Earned money cannot be moved because the " + (fromAgents ? "agents" : "DeenWallet") + " account would then hold less than "
                                + (fromAgents ? "the agents' wallets" : "the customers' balances") + ". "
                                + "The account holds SLE " + java.math.BigDecimal.valueOf(balance, 2).toPlainString()
                                + " and " + (fromAgents ? "agents" : "customers") + " are owed SLE " + java.math.BigDecimal.valueOf(owed.longValue(), 2).toPlainString()
                                + " (this move: SLE " + java.math.BigDecimal.valueOf(amount, 2).toPlainString() + ").");
            }
            return;
        }

        tx.executeWithoutResult(st -> em.createNativeQuery("UPDATE wallet_sweeps SET attempts = attempts + 1, updated_at = now() WHERE id = :id")
                .setParameter("id", id).executeUpdate());
        try {
            InternalTransferResult t = client.createInternalTransfer(
                    CreateInternalTransferRequest.of(new Money(CUR, amount), src, dst, "DeenWallet Transfer sweep " + ref), "sweep-" + id);
            if (t == null || t.id() == null || t.id().isBlank()) {
                log.warn("Wallet sweep {}: Monime returned no transfer id; will retry with the same key", ref);
                return;
            }
            applyStatus(id, t);
        } catch (ResourceAccessException e) {
            log.warn("Wallet sweep {} timed out; will retry with the same key", ref);
        } catch (RestClientResponseException e) {
            int s = e.getStatusCode().value();
            if (s == 429 || s == 408 || s == 409 || s >= 500) {
                log.warn("Wallet sweep {} got HTTP {} from Monime; will retry with the same key", ref, s);
                return;
            }
            log.error("Monime rejected wallet sweep {} (HTTP {})", ref, s);
            finish(id, "FAILED", "The payment provider rejected this move (HTTP " + s + ").");
        }
    }

    private void applyStatus(UUID id, InternalTransferResult t) {
        tx.executeWithoutResult(st -> em.createNativeQuery(
                "UPDATE wallet_sweeps SET monime_transfer_id = :m, updated_at = now() WHERE id = :id AND monime_transfer_id IS NULL")
                .setParameter("m", t.id()).setParameter("id", id).executeUpdate());
        String s = t.status() == null ? "" : t.status();
        if ("completed".equalsIgnoreCase(s)) {
            finish(id, "COMPLETED", null);
        } else if ("failed".equalsIgnoreCase(s)) {
            String reason = t.failureDetail() != null && t.failureDetail().message() != null
                    ? t.failureDetail().message() : "The payment provider could not complete this move.";
            finish(id, "FAILED", reason.length() > 450 ? reason.substring(0, 450) : reason);
        }
    }

    /** Only a PENDING row changes, so running it twice is harmless. */
    private void finish(UUID id, String status, String reason) {
        final String sql = "UPDATE wallet_sweeps SET status = :s, failure_reason = " + (reason == null ? "NULL" : ":r") + ", updated_at = now()"
                + ("COMPLETED".equals(status) ? ", completed_at = now()" : "") + " WHERE id = :id AND status = 'PENDING'";
        Integer changed = tx.execute(st -> {
            var q = em.createNativeQuery(sql).setParameter("s", status).setParameter("id", id);
            if (reason != null) q.setParameter("r", reason);
            return q.executeUpdate();
        });
        if (changed != null && changed > 0 && !"COMPLETED".equals(status)) {
            safety.alertOnce("sweep:" + id, "WALLET_SWEEP_FAILED", "Moving wallet fees failed",
                    "Moving earned money out of the DeenWallet account did not work (" + id + "). Customer balances are not affected. "
                            + (reason == null ? "" : reason));
        }
    }

    /** Asks Monime about moves that were sent but not confirmed, and gives up loudly on ones that never got an answer. */
    private void reconcileOpen() {
        @SuppressWarnings("unchecked")
        List<Object[]> open = em.createNativeQuery("SELECT id, monime_transfer_id FROM wallet_sweeps WHERE status = 'PENDING' "
                + "AND monime_transfer_id IS NOT NULL AND updated_at < now() - interval '5 seconds' ORDER BY created_at LIMIT 25").getResultList();
        for (Object[] r : open) {
            try {
                InternalTransferResult t = client.getInternalTransfer(String.valueOf(r[1]));
                if (t != null) applyStatus(UUID.fromString(String.valueOf(r[0])), t);
            } catch (RuntimeException e) {
                log.warn("Wallet sweep {} could not be checked: {}", r[0], e.toString());
            }
        }
        Integer stuck = tx.execute(st -> em.createNativeQuery("UPDATE wallet_sweeps SET status = 'REVIEW', failure_reason = 'Not confirmed after many tries', "
                + "updated_at = now() WHERE status = 'PENDING' AND monime_transfer_id IS NULL AND attempts >= 40 AND created_at < now() - interval '1 day'")
                .executeUpdate());
        if (stuck != null && stuck > 0) {
            safety.alertOnce("sweep-review:" + java.time.LocalDate.now(), "WALLET_SWEEP_REVIEW", "Wallet fees need a check",
                    stuck + " move(s) of earned money out of the DeenWallet account were not confirmed after a day. Check the Monime dashboard.");
        }
    }

    private static String clean(String s) {
        return s == null ? "" : s.trim();
    }
}
