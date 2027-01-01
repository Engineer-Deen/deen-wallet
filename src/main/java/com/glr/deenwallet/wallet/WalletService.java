package com.glr.deenwallet.wallet;

import com.fasterxml.jackson.databind.JsonNode;
import com.glr.deenwallet.config.ProviderConfig;
import com.glr.deenwallet.monime.CreatePayoutRequest;
import com.glr.deenwallet.monime.MonimeClient;
import com.glr.deenwallet.monime.Money;
import com.glr.deenwallet.monime.PayoutResult;
import com.glr.deenwallet.monime.ProviderKycResult;
import com.glr.deenwallet.transaction.BankAccountVerificationResponse;
import com.glr.deenwallet.transaction.BankOptionResponse;
import com.glr.deenwallet.transaction.BankTransferService;
import com.glr.deenwallet.user.User;
import com.glr.deenwallet.user.UserRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The Wallet screen of the admin app.
 *
 * SUPER_ADMIN: sees the real Monime balance and every payment and payout, can withdraw from the Monime
 *              account (mobile money or bank) and can transfer money to an admin's wallet.
 * ADMIN:       has a separate wallet (a ledger inside the same Monime account). A super admin pays into
 *              it; the admin can only withdraw from it.
 *
 * Money rules
 *   - Admin wallets are only a record of what is owed. The money stays in the Monime account.
 *   - A super admin can only transfer / withdraw what is NOT already owed to admin wallets or on its way out:
 *         withdrawable = Monime available - sum(admin wallets) - pending withdrawals.
 *   - A withdrawal first writes the debit and a PENDING row in ONE database transaction, then calls Monime
 *     with the idempotency key "wallet-wd-{id}". A definite rejection puts the money back; an unclear answer
 *     (timeout, 5xx) is retried with the same key by WalletReconcileJob, so a payout can never be sent twice.
 */
@Service
public class WalletService {

    private static final Logger log = LoggerFactory.getLogger(WalletService.class);

    static final String CURRENCY = "SLE";

    /** Money already promised out of the MAIN account: open main withdrawals plus main-to-WAEC moves still being sent. */
    private static final String MAIN_PENDING_SQL =
            "SELECT COALESCE((SELECT SUM(amount_value + fee_value) FROM wallet_withdrawals WHERE status IN ('PENDING', 'REVIEW') AND account = 'MAIN'), 0) "
                    + "+ COALESCE((SELECT SUM(amount_value) FROM wallet_account_transfers WHERE status IN ('PENDING', 'REVIEW') AND from_account = 'MAIN'), 0) "
                    + "+ COALESCE((SELECT SUM(amount_value) FROM wallet_customer_transfers WHERE status IN ('PENDING', 'REVIEW') AND account = 'MAIN'), 0)";
    /** Same for the WAEC pin account. */
    private static final String WAEC_PENDING_SQL =
            "SELECT COALESCE((SELECT SUM(amount_value + fee_value) FROM wallet_withdrawals WHERE status IN ('PENDING', 'REVIEW') AND account = 'WAEC'), 0) "
                    + "+ COALESCE((SELECT SUM(amount_value) FROM wallet_account_transfers WHERE status IN ('PENDING', 'REVIEW') AND from_account = 'WAEC'), 0)";
    /** Same for the agents account: open agent / super admin withdrawals from it plus moves out of it. */
    private static final String AGENTS_PENDING_SQL =
            "SELECT COALESCE((SELECT SUM(amount_value + fee_value) FROM wallet_withdrawals WHERE status IN ('PENDING', 'REVIEW') AND account = 'AGENTS'), 0) "
                    + "+ COALESCE((SELECT SUM(amount_value) FROM wallet_account_transfers WHERE status IN ('PENDING', 'REVIEW') AND from_account = 'AGENTS'), 0) "
                    + "+ COALESCE((SELECT SUM(amount_value) FROM wallet_customer_transfers WHERE status IN ('PENDING', 'REVIEW') AND account = 'AGENTS'), 0)";
    /** What the agents' wallets add up to (money owed to agents). */
    private static final String AGENT_OWED_SQL =
            "SELECT COALESCE(SUM(w.balance_value), 0) FROM admin_wallets w JOIN users u ON u.id = w.user_id WHERE u.role = 'AGENT'";
    private static final String NON_AGENT_HELD_SQL =
            "SELECT COALESCE(SUM(w.balance_value), 0) FROM admin_wallets w LEFT JOIN users u ON u.id = w.user_id WHERE COALESCE(u.role, '') <> 'AGENT'";
    private static final long MIN_MINOR = 100;                    // SLE 1.00
    private static final long MAX_MINOR = 10_000_000_000L;        // SLE 100,000,000.00
    private static final long ADVISORY_LOCK = 7_340_035L;
    /** The payout fee in percent, as text for the screens (for example "1%"). Set in Fees & Limits. */
    static String feePercentText() {
        return com.glr.deenwallet.settings.PlatformSettings.get(com.glr.deenwallet.settings.PlatformSettings.WALLET_PAYOUT).stripTrailingZeros().toPlainString() + "%";
    }
    private static final java.time.format.DateTimeFormatter WHEN =
            java.time.format.DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm 'UTC'", java.util.Locale.ENGLISH)
                    .withZone(java.time.ZoneOffset.UTC);

    /** The payout fee percent as a plain number for the agent screen (for example 1). */
    public static String withdrawFeePct() {
        return com.glr.deenwallet.settings.PlatformSettings.get(com.glr.deenwallet.settings.PlatformSettings.WALLET_PAYOUT).stripTrailingZeros().toPlainString();
    }

    /** Payout fee for an amount, in minor units: the wallet payout percent (1% by default), rounded half up. */
    static long feeOf(long minor) {
        return java.math.BigDecimal.valueOf(minor).multiply(com.glr.deenwallet.settings.PlatformSettings.fraction(com.glr.deenwallet.settings.PlatformSettings.WALLET_PAYOUT))
                .setScale(0, java.math.RoundingMode.HALF_UP).longValueExact();
    }
    static final Map<String, String> MOMO_PROVIDERS = new LinkedHashMap<>();
    static {
        MOMO_PROVIDERS.put("m17", "Orange Money");
        MOMO_PROVIDERS.put("m18", "Africell");
    }

    @PersistenceContext
    private EntityManager em;

    private final TransactionTemplate tx;
    private final WalletMonimeApi monimeApi;
    private final MonimeClient monimeClient;
    private final com.glr.deenwallet.monime.MonimeProperties monimeProps;
    private final BankTransferService banks;
    private final UserRepository users;
    private final PasswordEncoder passwordEncoder;
    private final WalletMailer emails;
    private final com.glr.deenwallet.audit.AuditService audit;
    private final ProviderConfig providerConfig;
    private final com.glr.deenwallet.safety.MoneySafetyService safety;
    private final com.glr.deenwallet.userwallet.UserWalletService customerWallet;

    public WalletService(TransactionTemplate tx, WalletMonimeApi monimeApi, MonimeClient monimeClient,
                         com.glr.deenwallet.monime.MonimeProperties monimeProps, BankTransferService banks,
                         UserRepository users, PasswordEncoder passwordEncoder, WalletMailer emails,
                         com.glr.deenwallet.audit.AuditService audit, ProviderConfig providerConfig,
                         com.glr.deenwallet.safety.MoneySafetyService safety,
                         com.glr.deenwallet.userwallet.UserWalletService customerWallet) {
        this.safety = safety;
        this.customerWallet = customerWallet;
        this.audit = audit;
        this.providerConfig = providerConfig;
        this.tx = tx;
        this.monimeApi = monimeApi;
        this.monimeClient = monimeClient;
        this.monimeProps = monimeProps;
        this.banks = banks;
        this.users = users;
        this.passwordEncoder = passwordEncoder;
        this.emails = emails;
    }

    // Views
    public record Summary(String role, boolean superAdmin, boolean configured, String error,
                          Long monimeAvailable, long heldForAdmins, long pendingOut, Long withdrawable,
                          long myBalance, long myPending, String currency,
                          boolean waecConfigured, Long waecAvailable, String waecError, Long waecWithdrawable,
                          boolean agentConfigured, Long agentAvailable, String agentError, Long agentWithdrawable, long agentOwed) { }

    public record AdminRow(UUID id, String name, String email, long balance) { }

    public record Activity(String kind, String id, Instant at, long amount, String status, String ownerName,
                           String detail, String reason) { }

    public record Detail(String label, String value) { }

    public record TxRow(String id, String type, long amount, String timestamp, String reference, Long balanceAfter,
                        String label, String detail, String dwCode, String customer, String status,
                        Long fee, List<Detail> details) { }

    public record TxPage(List<TxRow> rows, String next, String error) { }

    public record Options(List<Map<String, String>> momo, List<Map<String, String>> banks, String feePercent) { }

    public record Lookup(boolean ok, String holderName, String message) { }

    // Summary
    public Summary summary(User me) {
        boolean isSuper = isSuper(me);
        boolean configured = monimeApi.configured();
        String error = null;
        Long monime = null;
        if (isSuper) {
            if (!configured) {
                error = "The payment account is not set up on the server.";
            } else {
                try {
                    monime = monimeApi.availableBalance(false);
                } catch (IllegalStateException e) {
                    error = e.getMessage();
                }
            }
        }
        boolean waecConfigured = isSuper && monimeApi.waecConfigured();
        Long waecAvailable = null;
        String waecError = null;
        if (waecConfigured) {
            try {
                waecAvailable = monimeApi.waecAvailableBalance(false);
            } catch (IllegalStateException e) {
                waecError = e.getMessage();
            }
        }
        boolean agentConfigured = isSuper && monimeApi.agentConfigured();
        Long agentAvailable = null;
        String agentError = null;
        if (agentConfigured) {
            try {
                agentAvailable = monimeApi.agentAvailableBalance(false);
            } catch (IllegalStateException e) {
                agentError = e.getMessage();
            }
        }
        long agentOwed = isSuper ? scalar(AGENT_OWED_SQL) : 0L;
        long agentPending = isSuper && agentConfigured ? scalar(AGENTS_PENDING_SQL) : 0L;
        Long agentWithdrawable = agentAvailable == null ? null : Math.max(0, agentAvailable - agentPending - agentOwed);
        long agentsFree = agentAvailable == null ? 0L : Math.max(0, agentAvailable - agentPending);
        long held = isSuper ? heldInMain(agentsFree) : 0L;
        long pending = scalar(MAIN_PENDING_SQL);
        Long withdrawable = monime == null ? null : Math.max(0, monime - held - pending);
        Long waecWithdrawable = null;
        if (waecConfigured && waecAvailable != null) {
            waecWithdrawable = Math.max(0, waecAvailable - scalar(WAEC_PENDING_SQL));
        }
        long mine = 0;
        long minePending = 0;
        if (!isSuper) {
            mine = scalar("SELECT COALESCE((SELECT balance_value FROM admin_wallets WHERE user_id = :u), 0)", me.getId());
            minePending = scalar("SELECT COALESCE(SUM(amount_value), 0) FROM wallet_withdrawals "
                    + "WHERE owner_user_id = :u AND status IN ('PENDING', 'REVIEW')", me.getId());
        }
        return new Summary(me.getRole(), isSuper, configured, error, monime, isSuper ? held : 0, isSuper ? pending : 0,
                withdrawable, mine, minePending, CURRENCY,
                waecConfigured, waecAvailable, waecError, waecWithdrawable,
                agentConfigured, agentAvailable, agentError, agentWithdrawable, agentOwed);
    }

    /** Free money in the agents account (balance minus what is on its way out). 0 when it is not set up or cannot be read: the safe side. */
    private long agentsFreeOrZero(boolean fresh) {
        if (!monimeApi.agentConfigured()) return 0L;
        try {
            return Math.max(0L, monimeApi.agentAvailableBalance(fresh) - scalar(AGENTS_PENDING_SQL));
        } catch (IllegalStateException e) {
            return 0L;
        }
    }

    /** What stays held inside the MAIN account: admin wallets, plus any part of the agents' balances the agents account does not cover. */
    private long heldInMain(long agentsFree) {
        return scalar(NON_AGENT_HELD_SQL) + Math.max(0L, scalar(AGENT_OWED_SQL) - agentsFree);
    }

    /** Free leones in the MAIN account: its balance minus what is held for admin wallets and agents and what is already on its way out. Null when it cannot be read. */
    public Long mainFreeMinor() {
        try {
            long monime = monimeApi.availableBalance(true);
            long agentsFree = 0L;
            if (monimeApi.agentConfigured()) {
                agentsFree = Math.max(0L, monimeApi.agentAvailableBalance(true) - scalar(AGENTS_PENDING_SQL));
            }
            return Math.max(0L, monime - heldInMain(agentsFree) - scalar(MAIN_PENDING_SQL));
        } catch (RuntimeException e) {
            log.warn("Could not read the free money in the main account: {}", e.toString());
            return null;
        }
    }

    private long heldInMainTx(long agentsFree) {
        return scalarTx(NON_AGENT_HELD_SQL) + Math.max(0L, scalarTx(AGENT_OWED_SQL) - agentsFree);
    }

    private static String accountKey(String s) {
        if ("main".equalsIgnoreCase(s)) return "MAIN";
        if ("waec".equalsIgnoreCase(s)) return "WAEC";
        if ("agents".equalsIgnoreCase(s)) return "AGENTS";
        throw new IllegalArgumentException("Choose which account to move money from.");
    }

    private boolean acctConfigured(String key) {
        return "WAEC".equals(key) ? monimeApi.waecConfigured() : "AGENTS".equals(key) ? monimeApi.agentConfigured() : monimeApi.configured();
    }

    private String acctId(String key) {
        return "WAEC".equals(key) ? monimeApi.waecAccountId() : "AGENTS".equals(key) ? monimeApi.agentAccountId() : monimeApi.accountId().trim();
    }

    private long acctBalance(String key, boolean fresh) {
        return "WAEC".equals(key) ? monimeApi.waecAvailableBalance(fresh) : "AGENTS".equals(key) ? monimeApi.agentAvailableBalance(fresh) : monimeApi.availableBalance(fresh);
    }

    @SuppressWarnings("unchecked")
    private void requireApprovedAgent(UUID userId) {
        List<Object> st = em.createNativeQuery("SELECT status FROM agent_profiles WHERE user_id = :u").setParameter("u", userId).getResultList();
        if (st.isEmpty() || !"APPROVED".equals(String.valueOf(st.get(0)))) throw new IllegalArgumentException("Your agent account is not approved.");
    }

    // Live Monime lists (super admin)
    /** waec = false: the main account; true: the separate WAEC pin account. */
    public TxPage transactions(String type, String after, boolean waec) {
        return transactions(type, after, 20, waec);
    }

    /**
     * Searches the latest payments or payouts (up to 600) for a DeenWallet reference, a payment-service reference,
     * a customer name, phone or email.
     */
    public TxPage search(String type, String q, boolean waec) {
        String needle = q == null ? "" : q.trim().toLowerCase();
        if (needle.isEmpty()) return transactions(type, null, 20, waec);
        List<TxRow> found = new ArrayList<>();
        String cursor = null;
        String error = null;
        for (int page = 0; page < 12; page++) {
            TxPage p = transactions(type, cursor, 50, waec);
            if (p.error() != null) { error = p.error(); break; }
            for (TxRow r : p.rows()) {
                if (rowMatches(r, needle)) found.add(r);
            }
            cursor = p.next();
            if (cursor == null) break;
        }
        return new TxPage(found, null, found.isEmpty() ? error : null);
    }

    private static boolean rowMatches(TxRow r, String needle) {
        if (contains(r.id(), needle) || contains(r.reference(), needle) || contains(r.dwCode(), needle)
                || contains(r.customer(), needle)) return true;
        if (r.details() != null) {
            for (Detail d : r.details()) {
                if (contains(d.value(), needle)) return true;
            }
        }
        return false;
    }

    private static boolean contains(String s, String needle) {
        return s != null && s.toLowerCase().contains(needle);
    }

    /** Short reference shown to admins for a wallet withdrawal (also used in the email). */
    static String refOf(UUID id) {
        return "WD-" + id.toString().substring(0, 8).toUpperCase();
    }

    private static final java.util.regex.Pattern UUID_RE =
            java.util.regex.Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    /** Any DeenWallet transaction id the payment service echoed back inside the ownership graph or metadata. */
    private static void collectUuids(JsonNode n, Set<String> out) {
        String text = n.path("ownershipGraph").toString() + " " + n.path("metadata").toString();
        var m = UUID_RE.matcher(text);
        while (m.find()) out.add(m.group().toLowerCase());
    }

    private TxPage transactions(String type, String after, int limit, boolean waec) {
        JsonNode root;
        try {
            root = monimeApi.transactions(type, after, limit, waec);
        } catch (IllegalStateException e) {
            return new TxPage(List.of(), null, e.getMessage());
        }
        JsonNode result = root.path("result");
        List<JsonNode> items = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        if (result.isArray()) {
            for (JsonNode n : result) {
                items.add(n);
                collectOwnerIds(n.path("ownershipGraph").path("owner"), ids, 0);
                collectUuids(n, ids);
            }
        }
        Set<String> refs = new HashSet<>();
        for (JsonNode n : items) {
            String r = text(n.path("reference"));
            if (r != null) refs.add(r);
        }
        Map<String, String> payoutByRef = payoutIdsByReference(refs);
        ids.addAll(payoutByRef.values());
        Map<String, Match> matches = match(ids);
        List<Draft> drafts = new ArrayList<>();
        for (JsonNode n : items) {
            Draft d = new Draft();
            d.id = n.path("id").asText("");
            d.kind = n.path("type").asText("");
            d.amount = n.path("amount").path("value").asLong(0);
            d.ts = n.path("timestamp").asText(null);
            d.ref = n.path("reference").asText(null);
            JsonNode after1 = n.path("financialAccount").path("balance").path("after").path("value");
            d.balanceAfter = after1.isNumber() ? after1.asLong() : null;
            d.topOwner = text(n.path("ownershipGraph").path("owner").path("id"));
            String feeCode = text(n.path("originatingFee").path("code"));
            String reversal = text(n.path("originatingReversal").path("originTxnId"));
            if (reversal == null) reversal = text(n.path("originatingReversal").path("originTxnRef"));
            Set<String> owners = new HashSet<>();
            collectOwnerIds(n.path("ownershipGraph").path("owner"), owners, 0);
            collectUuids(n, owners);
            if (d.ref != null && payoutByRef.containsKey(d.ref)) owners.add(payoutByRef.get(d.ref));
            String ownerType = firstOwnerType(n.path("ownershipGraph").path("owner"));
            Match m = null;
            for (String o : owners) {
                if (matches.containsKey(o)) { m = matches.get(o); break; }
            }
            boolean credit = "credit".equals(d.kind);
            d.details = new ArrayList<>();
            if (feeCode != null) {
                d.isFee = true;
                d.label = "Service fee";
                d.detail = feeCode;
            } else if (reversal != null) {
                d.label = "Reversal";
            } else if (m != null && m.withdrawalOwner != null) {
                // An admin / super admin withdrawal made from the wallet screen.
                d.label = "Withdrawal";
                d.dwCode = m.code;
                d.detail = m.withdrawalOwner;
                d.customer = m.withdrawalOwner;
                d.status = m.withdrawalStatus;
                d.fee = m.withdrawalFee;
                d.freeWd = m.freeWd;
                d.details.addAll(m.base);
            } else if (m != null) {
                // A customer conversion: the payment in, or the payout out to the receiver.
                d.label = credit ? "Customer payment" : (m.refund ? "Refund to customer" : "Money out");
                d.dwCode = m.code;
                d.customer = m.customer;
                d.status = m.status;
                d.detail = credit ? m.service : (m.refund ? m.service : "customer conversion");
                d.details.addAll(m.base);
                Long f = credit ? m.depositFee : m.payoutFee;
                if (f != null && !m.refund) d.fee = f;
            } else if (ownerType != null && ownerType.contains("internal_transfer")) {
                d.label = "Internal transfer";
            } else {
                d.label = credit ? "Payment received" : "Money sent out";
                if (ownerType != null) d.detail = ownerType.replace('_', ' ');
            }
            drafts.add(d);
        }
        // A separate Monime fee line that belongs to a payout on this page is folded into that payout.
        for (Draft f : drafts) {
            if (!f.isFee || f.topOwner == null) continue;
            for (Draft o : drafts) {
                if (o == f || o.isFee || !"debit".equals(o.kind) || !f.topOwner.equals(o.topOwner)) continue;
                o.foldedFee += f.amount;
                // The fee is taken right after the payout, so the balance left after BOTH is the lower of the two balances.
                if (f.balanceAfter != null && (o.balanceAfter == null || f.balanceAfter < o.balanceAfter)) o.balanceAfter = f.balanceAfter;
                f.folded = true;
                break;
            }
        }
        List<TxRow> rows = new ArrayList<>();
        for (Draft d : drafts) {
            if (d.folded) continue;
            Long fee = d.freeWd ? Long.valueOf(0) : (d.foldedFee > 0 ? Long.valueOf(d.foldedFee) : d.fee);
            List<Detail> details = new ArrayList<>(d.details);
            if (d.freeWd) {
                details.add(new Detail("Service fee", "Free"));
            } else if (fee != null && !d.isFee) {
                details.add(new Detail("Service fee", money(fee)));
                if ("debit".equals(d.kind)) details.add(new Detail("Total taken from the balance", money(d.amount + fee)));
            }
            if (d.isFee && d.detail != null) details.add(new Detail("Fee type", d.detail));
            if (d.balanceAfter != null) details.add(new Detail("Account balance after", money(d.balanceAfter)));
            if (d.ref != null) details.add(new Detail("Monime reference", d.ref));
            rows.add(new TxRow(d.id, d.kind, d.amount, d.ts, d.ref, d.balanceAfter, d.label, d.detail, d.dwCode,
                    d.customer, d.status, fee, details));
        }
        String next = text(root.path("pagination").path("next"));
        return new TxPage(rows, next, null);
    }

    /** payout ids (as known to the payment service) for the given financial-transaction references. */
    @SuppressWarnings("unchecked")
    private Map<String, String> payoutIdsByReference(Set<String> refs) {
        Map<String, String> out = new LinkedHashMap<>();
        if (refs.isEmpty()) return out;
        try {
            List<Object[]> rows = em.createNativeQuery(
                            "SELECT txn_reference, payout_id FROM wallet_payout_refs WHERE txn_reference IN (:refs)")
                    .setParameter("refs", refs).getResultList();
            for (Object[] r : rows) out.put((String) r[0], (String) r[1]);
        } catch (RuntimeException e) {
            log.warn("Wallet: reference lookup failed: {}", e.toString());
        }
        return out;
    }

    /**
     * Learns which payment-service reference belongs to which payout (customer payouts and wallet withdrawals), a few
     * per run, newest first. This is what lets a line in the Payouts list show its DeenWallet reference.
     * Called by WalletReconcileJob.
     */
    @SuppressWarnings("unchecked")
    void syncPayoutRefs() {
        if (!monimeApi.configured()) return;
        List<Object> pending = em.createNativeQuery(
                "SELECT p.pid FROM ("
                        + "SELECT monime_payout_id AS pid, created_at FROM wallet_withdrawals WHERE monime_payout_id IS NOT NULL "
                        + "UNION ALL SELECT monime_payout_id, created_at FROM transactions WHERE monime_payout_id IS NOT NULL AND created_at > now() - interval '45 days' "
                        + "UNION ALL SELECT refund_payout_id, created_at FROM transactions WHERE refund_payout_id IS NOT NULL AND created_at > now() - interval '45 days'"
                        + ") p LEFT JOIN wallet_payout_refs r ON r.payout_id = p.pid "
                        + "WHERE r.payout_id IS NULL OR (r.txn_reference IS NULL AND r.attempts < 10 AND r.last_try < now() - interval '2 minutes') "
                        + "ORDER BY p.created_at DESC LIMIT 20").getResultList();
        for (Object o : pending) {
            String payoutId = String.valueOf(o);
            String ref;
            try {
                ref = monimeApi.payoutReference(payoutId);
            } catch (RuntimeException e) {
                log.debug("Wallet: could not read the reference of payout {}: {}", payoutId, e.toString());
                continue;
            }
            final String finalRef = ref;
            tx.executeWithoutResult(st -> {
                if (finalRef != null) {
                    em.createNativeQuery("INSERT INTO wallet_payout_refs (payout_id, txn_reference, attempts, last_try) VALUES (:p, :r, 1, now()) "
                                    + "ON CONFLICT (payout_id) DO UPDATE SET txn_reference = EXCLUDED.txn_reference, attempts = wallet_payout_refs.attempts + 1, last_try = now()")
                            .setParameter("p", payoutId).setParameter("r", finalRef).executeUpdate();
                } else {
                    em.createNativeQuery("INSERT INTO wallet_payout_refs (payout_id, attempts, last_try) VALUES (:p, 1, now()) "
                                    + "ON CONFLICT (payout_id) DO UPDATE SET attempts = wallet_payout_refs.attempts + 1, last_try = now()")
                            .setParameter("p", payoutId).executeUpdate();
                }
            });
        }
    }

    private static final class Draft {
        String id, kind, ts, ref, label, detail, dwCode, customer, status, topOwner;
        long amount;
        Long balanceAfter;
        Long fee;
        long foldedFee;
        boolean isFee, folded, freeWd;
        List<Detail> details;
    }

    private record Match(String code, String customer, String service, String status, boolean refund,
                         String withdrawalOwner, String withdrawalStatus, List<Detail> base,
                         Long depositFee, Long payoutFee, Long withdrawalFee, boolean freeWd) { }

    private static void add(List<Detail> list, String label, Object value) {
        if (value == null) return;
        String s = String.valueOf(value).trim();
        if (s.isEmpty() || "null".equals(s)) return;
        list.add(new Detail(label, s));
    }

    private static String pretty(Object o) {
        if (o == null) return null;
        String s = String.valueOf(o).replace('_', ' ').toLowerCase();
        return s.isEmpty() ? null : Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    private static String when(Object ts) {
        Instant i = instant(ts);
        return i == null ? null : WHEN.format(i);
    }

    private static Long minor(Object o) {
        return o instanceof Number n ? n.longValue() : null;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Match> match(Set<String> ids) {
        Map<String, Match> out = new LinkedHashMap<>();
        if (ids.isEmpty()) return out;
        List<UUID> uuids = new ArrayList<>();
        for (String s : ids) {
            if (UUID_RE.matcher(s).matches()) {
                try { uuids.add(UUID.fromString(s)); } catch (IllegalArgumentException ignored) { }
            }
        }
        var tq = em.createNativeQuery(
                        "SELECT t.monime_payment_code_id, t.monime_payout_id, t.refund_payout_id, t.transaction_code, "
                                + "u.full_name, t.service_type, t.status, u.email, u.phone, t.source_provider_id, t.source_phone, "
                                + "t.amount_value, t.fee_value, t.total_charged_value, t.monime_deposit_fee_value, "
                                + "t.monime_withdrawal_fee_value, t.destination_provider_id, t.destination_phone, "
                                + "t.destination_holder_name, t.destination_bank_name, t.destination_bank_account_number, "
                                + "t.destination_bank_holder_name, t.created_at, t.paid_in_at, t.failure_reason, t.id "
                                + "FROM transactions t LEFT JOIN users u ON u.id = t.user_id "
                                + "WHERE t.monime_payment_code_id IN (:ids) OR t.monime_payout_id IN (:ids) OR t.refund_payout_id IN (:ids)"
                                + (uuids.isEmpty() ? "" : " OR t.id IN (:uuids)"))
                .setParameter("ids", ids);
        if (!uuids.isEmpty()) tq.setParameter("uuids", uuids);
        List<Object[]> t = tq.getResultList();
        for (Object[] r : t) {
            String pay = (String) r[0];
            String payout = (String) r[1];
            String refund = (String) r[2];
            String code = (String) r[3];
            String name = (String) r[4];
            String service = r[5] == null ? null : String.valueOf(r[5]).replace('_', ' ').toLowerCase();
            String status = r[6] == null ? null : String.valueOf(r[6]);
            List<Detail> base = new ArrayList<>();
            add(base, "Customer", name);
            add(base, "Customer email", r[7]);
            add(base, "Customer phone", r[8]);
            add(base, "DeenWallet reference", code);
            add(base, "Service", pretty(r[5]));
            add(base, "Status", pretty(r[6]));
            String from = r[9] == null && r[10] == null ? null
                    : (r[9] == null ? "" : MOMO_PROVIDERS.getOrDefault((String) r[9], (String) r[9]) + " ") + (r[10] == null ? "" : r[10]);
            add(base, "Paid from", from);
            if (r[19] != null) {
                add(base, "Sent to", r[19] + " " + (r[20] == null ? "" : r[20]) + (r[21] == null ? "" : " (" + r[21] + ")"));
            } else if (r[17] != null) {
                add(base, "Sent to", (r[16] == null ? "" : MOMO_PROVIDERS.getOrDefault((String) r[16], (String) r[16]) + " ")
                        + r[17] + (r[18] == null ? "" : " (" + r[18] + ")"));
            }
            Long amt = minor(r[11]);
            Long chargedFee = minor(r[12]);
            Long total = minor(r[13]);
            if (amt != null) add(base, "Amount sent to receiver", money(amt));
            if (chargedFee != null) add(base, "Fee charged to customer", money(chargedFee));
            if (total != null) add(base, "Total paid by customer", money(total));
            add(base, "Created", when(r[22]));
            add(base, "Payment received", when(r[23]));
            add(base, "Failure reason", r[24]);
            Match m = new Match(code, name, service, status, false, null, null, base, minor(r[14]), minor(r[15]), null, false);
            Match mRefund = new Match(code, name, service, status, true, null, null, base, minor(r[14]), minor(r[15]), null, false);
            if (pay != null) out.putIfAbsent(pay, m);
            if (payout != null) out.putIfAbsent(payout, m);
            if (refund != null) out.putIfAbsent(refund, mRefund);
            if (r[25] != null) out.putIfAbsent(String.valueOf(r[25]).toLowerCase(), m);
        }
        List<Object[]> w = em.createNativeQuery(
                        "SELECT w.monime_payout_id, u.full_name, w.status, w.method, w.provider_id, w.destination, w.holder_name, "
                                + "w.amount_value, w.fee_value, w.created_at, w.failure_reason, u.email, w.id, w.scope FROM wallet_withdrawals w "
                                + "LEFT JOIN users u ON u.id = w.owner_user_id WHERE w.monime_payout_id IN (:ids)")
                .setParameter("ids", ids).getResultList();
        for (Object[] r : w) {
            String owner = r[1] == null ? "Admin" : (String) r[1];
            List<Detail> base = new ArrayList<>();
            String wref = r[12] == null ? null : refOf((UUID) r[12]);
            add(base, "DeenWallet reference", wref);
            add(base, "Withdrawn by", owner);
            add(base, "Admin email", r[11]);
            add(base, "Status", pretty(r[2]));
            String dest = ("momo".equals(r[3]) ? MOMO_PROVIDERS.getOrDefault((String) r[4], "Mobile money") : "Bank") + " " + r[5];
            add(base, "Sent to", dest + (r[6] == null ? "" : " (" + r[6] + ")"));
            add(base, "Amount", money(((Number) r[7]).longValue()));
            add(base, "Requested", when(r[9]));
            add(base, "Failure reason", r[10]);
            out.put((String) r[0], new Match(wref, null, null, null, false, owner, (String) r[2], base, null, null,
                    "ADMIN".equals(r[13]) || "AGENT".equals(r[13]) ? Long.valueOf(0) : (minor(r[8]) != null && minor(r[8]) > 0 ? minor(r[8]) : null),
                    "ADMIN".equals(r[13]) || "AGENT".equals(r[13])));
        }
        return out;
    }

    private static void collectOwnerIds(JsonNode owner, Set<String> out, int depth) {
        if (owner == null || owner.isMissingNode() || owner.isNull() || depth > 5) return;
        String id = text(owner.path("id"));
        if (id != null) out.add(id);
        collectOwnerIds(owner.path("owner"), out, depth + 1);
    }

    private static String firstOwnerType(JsonNode owner) {
        for (int i = 0; i < 6 && owner != null && !owner.isMissingNode() && !owner.isNull(); i++) {
            String t = text(owner.path("type"));
            if (t != null) return t.toLowerCase();
            owner = owner.path("owner");
        }
        return null;
    }

    private static String text(JsonNode n) {
        if (n == null || n.isMissingNode() || n.isNull()) return null;
        String s = n.asText(null);
        return s == null || s.isBlank() ? null : s;
    }

    // Activity, admins, options, lookup
    @SuppressWarnings("unchecked")
    public List<Activity> activity(User me) {
        boolean isSuper = isSuper(me);
        List<Activity> out = new ArrayList<>();
        String scopeW = isSuper ? "" : "WHERE w.owner_user_id = :u ";
        var wq = em.createNativeQuery(
                "SELECT w.id, w.created_at, w.amount_value, w.status, u.full_name, w.method, w.provider_id, w.destination, "
                        + "w.holder_name, w.failure_reason, w.scope, w.account FROM wallet_withdrawals w "
                        + "LEFT JOIN users u ON u.id = w.owner_user_id " + scopeW + "ORDER BY w.created_at DESC LIMIT 50");
        if (!isSuper) wq.setParameter("u", me.getId());
        for (Object[] r : (List<Object[]>) wq.getResultList()) {
            String detail = ("momo".equals(r[5]) ? MOMO_PROVIDERS.getOrDefault((String) r[6], "Mobile money") : "Bank")
                    + " " + r[7] + (r[8] == null ? "" : " (" + r[8] + ")")
                    + ("WAEC".equals(r[11]) ? " | from the WAEC pin account" : "AGENTS".equals(r[11]) ? " | from the agents account" : "");
            out.add(new Activity("withdrawal", String.valueOf(r[0]), instant(r[1]), ((Number) r[2]).longValue(),
                    (String) r[3], r[4] == null ? "Admin" : (String) r[4], detail, (String) r[9]));
        }
        String scopeE = isSuper ? "" : "AND e.user_id = :u ";
        var eq = em.createNativeQuery(
                "SELECT e.id, e.created_at, e.amount_value, u.full_name, e.counterparty_name, e.note FROM wallet_entries e "
                        + "LEFT JOIN users u ON u.id = e.user_id WHERE e.kind = 'TRANSFER_IN' " + scopeE
                        + "ORDER BY e.created_at DESC LIMIT 50");
        if (!isSuper) eq.setParameter("u", me.getId());
        for (Object[] r : (List<Object[]>) eq.getResultList()) {
            String from = r[4] == null ? "Super admin" : (String) r[4];
            String detail = isSuper ? "Transfer to " + (r[3] == null ? "admin" : r[3])
                    : "Received from " + from;
            if (r[5] != null && !String.valueOf(r[5]).isBlank()) detail += " - " + r[5];
            out.add(new Activity("transfer", String.valueOf(r[0]), instant(r[1]), ((Number) r[2]).longValue(),
                    "COMPLETED", r[3] == null ? "Admin" : (String) r[3], detail, null));
        }
        String scopeC = isSuper ? "" : "AND e.user_id = :u ";
        var kq = em.createNativeQuery(
                "SELECT e.id, e.created_at, e.amount_value, u.full_name, e.counterparty_name FROM wallet_entries e "
                        + "LEFT JOIN users u ON u.id = e.user_id WHERE e.kind = 'CASHOUT_PAID' " + scopeC
                        + "ORDER BY e.created_at DESC LIMIT 30");
        if (!isSuper) kq.setParameter("u", me.getId());
        for (Object[] r : (List<Object[]>) kq.getResultList()) {
            out.add(new Activity("cashout", String.valueOf(r[0]), instant(r[1]), ((Number) r[2]).longValue(), "COMPLETED",
                    r[3] == null ? "Admin" : (String) r[3], "Cash paid to " + (r[4] == null ? "a customer" : r[4]) + (isSuper && r[3] != null ? " by " + r[3] : ""), null));
        }
        if (isSuper) {
            for (Object[] r : (List<Object[]>) em.createNativeQuery(
                    "SELECT t.id, t.created_at, t.amount_value, t.status, u.full_name, t.from_account, t.failure_reason, t.to_account "
                            + "FROM wallet_account_transfers t LEFT JOIN users u ON u.id = t.created_by "
                            + "ORDER BY t.created_at DESC LIMIT 30").getResultList()) {
                String fromName = accountName(String.valueOf(r[5]));
                String detail = Character.toUpperCase(fromName.charAt(0)) + fromName.substring(1) + " to " + accountName(String.valueOf(r[7]));
                out.add(new Activity("account_transfer", String.valueOf(r[0]), instant(r[1]), ((Number) r[2]).longValue(),
                        (String) r[3], r[4] == null ? "Automatic top-up" : (String) r[4], detail, (String) r[6]));
            }
        }
        var cq = em.createNativeQuery(
                "SELECT t.id, t.created_at, t.amount_value, t.status, s.full_name, c.full_name, t.failure_reason "
                        + "FROM wallet_customer_transfers t LEFT JOIN users s ON s.id = t.sender_id LEFT JOIN users c ON c.id = t.customer_id "
                        + (isSuper ? "" : "WHERE t.sender_id = :u ") + "ORDER BY t.created_at DESC LIMIT 30");
        if (!isSuper) cq.setParameter("u", me.getId());
        for (Object[] r : (List<Object[]>) cq.getResultList()) {
            out.add(new Activity("customer_transfer", String.valueOf(r[0]), instant(r[1]), ((Number) r[2]).longValue(), (String) r[3],
                    r[4] == null ? "Admin" : (String) r[4], "To " + (r[5] == null ? "customer" : (String) r[5]), (String) r[6]));
        }
        out.sort(Comparator.comparing(Activity::at, Comparator.nullsLast(Comparator.reverseOrder())));
        return out.size() > 60 ? new ArrayList<>(out.subList(0, 60)) : out;
    }

    @SuppressWarnings("unchecked")
    public List<AdminRow> admins() {
        List<Object[]> rows = em.createNativeQuery(
                "SELECT u.id, u.full_name || CASE WHEN u.role = 'AGENT' THEN ' (agent)' ELSE '' END, u.email, COALESCE(w.balance_value, 0) FROM users u "
                        + "LEFT JOIN admin_wallets w ON w.user_id = u.id WHERE (u.role = 'ADMIN' OR (u.role = 'AGENT' AND EXISTS (SELECT 1 FROM agent_profiles p WHERE p.user_id = u.id AND p.status = 'APPROVED'))) AND u.active = true "
                        + "ORDER BY u.full_name").getResultList();
        List<AdminRow> out = new ArrayList<>();
        for (Object[] r : rows) {
            out.add(new AdminRow((UUID) r[0], (String) r[1], (String) r[2], ((Number) r[3]).longValue()));
        }
        return out;
    }

    public Options options() {
        List<Map<String, String>> momo = new ArrayList<>();
        MOMO_PROVIDERS.forEach((id, name) -> momo.add(Map.of("id", id, "name", name)));
        List<Map<String, String>> bankList = new ArrayList<>();
        try {
            for (BankOptionResponse b : banks.listAvailableBanks()) {
                if (b.available()) bankList.add(Map.of("id", b.providerId(), "name", b.name()));
            }
        } catch (RuntimeException e) {
            log.warn("Wallet: could not load the bank list: {}", e.toString());
        }
        return new Options(momo, bankList, feePercentText());
    }

    public Lookup lookup(User me, String method, String providerId, String destination) {
        try {
            Dest d = resolveDestination(me, method, providerId, destination);
            return new Lookup(true, d.holder, null);
        } catch (IllegalArgumentException | IllegalStateException e) {
            return new Lookup(false, null, e.getMessage());
        } catch (RuntimeException e) {
            return new Lookup(false, null, "The account name could not be checked right now.");
        }
    }

    // Number detection and saved accounts
    public record Detect(boolean ok, String providerId, String providerName, String holderName, String message) { }

    public record Saved(String id, String method, String providerId, String providerName, String destination, String holderName) { }

    private static final int MAX_SAVED = 30;

    /** Mobile money: from the 8 digits after +232 work out the network and the name on the number (same lookup the customer app uses). */
    public Detect detect(User me, String phone) {
        String digits = phone == null ? "" : phone.replaceAll("\\D", "");
        if (digits.startsWith("232") && digits.length() > 8) digits = digits.substring(3);
        if (digits.startsWith("0") && digits.length() > 8) digits = digits.substring(1);
        if (!digits.matches("^\\d{8}$")) return new Detect(false, null, null, null, "Enter the 8 digits after +232, for example 77123456.");
        String provider = providerFor(digits);
        if (provider == null) return new Detect(false, null, null, null, "This number is not an Orange Money or Africell number.");
        if (!MOMO_PROVIDERS.containsKey(provider)) {
            return new Detect(false, provider, null, null, "This network is not available for withdrawals yet.");
        }
        String name = MOMO_PROVIDERS.get(provider);
        try {
            Dest d = resolveDestination(me, "momo", provider, "+232" + digits);
            if (d.holder() == null || d.holder().isBlank()) {
                return new Detect(true, provider, name, null, "The network did not return a name for this number.");
            }
            return new Detect(true, provider, name, d.holder(), null);
        } catch (IllegalArgumentException | IllegalStateException e) {
            return new Detect(false, provider, name, null, e.getMessage());
        } catch (RuntimeException e) {
            return new Detect(false, provider, name, null, "The account name could not be checked right now.");
        }
    }

    private String providerFor(String local8) {
        Map<String, List<String>> prefixes = providerConfig.getPrefixes();
        if (prefixes == null) return null;
        for (int len = 2; len >= 1; len--) {
            String prefix = local8.substring(0, len);
            for (Map.Entry<String, List<String>> e : prefixes.entrySet()) {
                if (e.getValue() != null && e.getValue().contains(prefix)) return e.getKey();
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    public List<Saved> saved(User me) {
        List<Object[]> rows = em.createNativeQuery(
                        "SELECT CAST(id AS text), method, provider_id, provider_name, destination, holder_name "
                                + "FROM admin_saved_accounts WHERE owner_user_id = :u ORDER BY created_at DESC LIMIT 100")
                .setParameter("u", me.getId()).getResultList();
        List<Saved> out = new ArrayList<>();
        for (Object[] r : rows) {
            String holder = (String) r[5];
            out.add(new Saved((String) r[0], (String) r[1], (String) r[2], (String) r[3], (String) r[4],
                    holder == null || holder.isBlank() ? null : holder));
        }
        return out;
    }

    /** Checks the account with the provider, then remembers it for this admin only. */
    public Saved addSaved(User me, String method, String providerId, String destination) {
        if (!isSuper(me) && !"ADMIN".equals(me.getRole())) throw new IllegalArgumentException("Only admins can use the wallet.");
        Dest d = resolveDestination(me, method, providerId, destination);
        storeSaved(me, d);
        audit.record(me, "WALLET", "SAVED_ACCOUNT_ADD", "Saved a withdrawal account", null,
                d.holder() == null || d.holder().isBlank() ? null : d.holder(), d.label(), null);
        return saved(me).stream()
                .filter(s -> s.method().equals(d.method()) && s.providerId().equals(d.providerId()) && s.destination().equals(d.destination()))
                .findFirst().orElse(null);
    }

    public void deleteSaved(User me, UUID id) {
        if (id == null) throw new IllegalArgumentException("Choose an account to remove.");
        int n = tx.execute(st -> em.createNativeQuery("DELETE FROM admin_saved_accounts WHERE id = :i AND owner_user_id = :u")
                .setParameter("i", id).setParameter("u", me.getId()).executeUpdate());
        if (n == 0) throw new IllegalArgumentException("That saved account was not found.");
        audit.record(me, "WALLET", "SAVED_ACCOUNT_REMOVE", "Removed a saved withdrawal account", null, null, null, null);
    }

    private void storeSaved(User me, Dest d) {
        tx.executeWithoutResult(st -> {
            long count = ((Number) em.createNativeQuery("SELECT COUNT(*) FROM admin_saved_accounts WHERE owner_user_id = :u")
                    .setParameter("u", me.getId()).getSingleResult()).longValue();
            em.createNativeQuery("INSERT INTO admin_saved_accounts (id, owner_user_id, method, provider_id, provider_name, destination, holder_name) "
                            + "VALUES (:id, :o, :m, :p, :pn, :d, :h) "
                            + "ON CONFLICT (owner_user_id, method, provider_id, destination) DO UPDATE SET holder_name = EXCLUDED.holder_name, provider_name = EXCLUDED.provider_name")
                    .setParameter("id", UUID.randomUUID()).setParameter("o", me.getId()).setParameter("m", d.method())
                    .setParameter("p", d.providerId()).setParameter("pn", d.providerName() == null ? "" : d.providerName())
                    .setParameter("d", d.destination()).setParameter("h", d.holder() == null ? "" : d.holder())
                    .executeUpdate();
            if (count >= MAX_SAVED) {
                em.createNativeQuery("DELETE FROM admin_saved_accounts WHERE owner_user_id = :o AND id IN ("
                                + "SELECT id FROM admin_saved_accounts WHERE owner_user_id = :o ORDER BY created_at DESC OFFSET :keep)")
                        .setParameter("o", me.getId()).setParameter("keep", MAX_SAVED).executeUpdate();
            }
        });
    }

    // Transfer (super admin -> admin wallet)
    public Summary transfer(User me, UUID adminId, BigDecimal amount, String note, String pin) {
        requireSuper(me);
        safety.requireOpenForAdmins();
        verifyPin(me, pin);
        long minor = toMinor(amount);
        requireWithinSingleLimit(me, minor);
        if (adminId == null) throw new IllegalArgumentException("Choose an admin.");
        User target = users.findById(adminId).orElseThrow(() -> new IllegalArgumentException("That admin was not found."));
        boolean agentTarget = "AGENT".equals(target.getRole());
        if (agentTarget) requireApprovedAgent(target.getId());
        if (!("ADMIN".equals(target.getRole()) || agentTarget) || !target.isActive()) {
            throw new IllegalArgumentException("Money can only be sent to an active admin or approved agent account.");
        }
        String cleanNote = note == null ? null : note.trim();
        if (cleanNote != null && cleanNote.length() > 300) cleanNote = cleanNote.substring(0, 300);
        if (cleanNote != null && cleanNote.isEmpty()) cleanNote = null;
        final String finalNote = cleanNote;
        long monime = monimeApi.availableBalance(true);
        final long agentsFree = agentsFreeOrZero(true);
        final AtomicLong newBalance = new AtomicLong();

        tx.executeWithoutResult(st -> {
            lockPlatform();
            long held = heldInMainTx(agentsFree);
            long pending = scalarTx(MAIN_PENDING_SQL);
            long free = monime - held - pending;
            if (minor > free) {
                throw new IllegalArgumentException("Not enough free money in the DeenWallet balance. Available to send: "
                        + money(Math.max(0, free)) + ".");
            }
            long after = credit(target.getId(), minor);
            newBalance.set(after);
            insertEntry(target.getId(), "TRANSFER_IN", minor, after, finalNote, me.getId(), me.getFullName(), null, me.getId());
        });
        log.info("Wallet: {} transferred {} to admin {}", me.getEmail(), money(minor), target.getEmail());
        safety.alert("WALLET_TRANSFER", "Wallet transfer", me.getFullName() + " sent " + money(minor) + " to the wallet of " + target.getFullName() + ".");
        audit.record(me, "WALLET", "WALLET_TRANSFER", "Sent " + money(minor) + " to an admin wallet", target.getId(),
                target.getFullName(), finalNote, null);
        try {
            emails.sendWalletTransferEmail(target, true, me.getFullName(), money(minor), finalNote, money(newBalance.get()));
            emails.sendWalletTransferEmail(me, false, target.getFullName(), money(minor), finalNote, null);
        } catch (RuntimeException e) {
            log.warn("Wallet: could not queue the transfer emails: {}", e.toString());
        }
        return summary(me);
    }

    // Send money to a DeenWallet customer (admin or super admin -> the customer's balance), free
    public record CustomerTarget(String name, String phone, String accountNumber) { }

    void requireAdminRole(User me) {
        if (!isSuper(me) && !"ADMIN".equals(me.getRole())) throw new IllegalArgumentException("Only admins can use the wallet.");
    }

    static String maskPhone(String p) {
        if (p == null || p.length() < 8) return "";
        return p.substring(0, 4) + " *** " + p.substring(p.length() - 3);
    }

    /** Shows who a phone number or 9-digit account number belongs to, so the admin can check before sending. */
    public CustomerTarget lookupCustomer(User me, String to) {
        requireAdminRole(me);
        User c = customerWallet.findCustomerByNumber(to);
        return new CustomerTarget(c.getFullName(), maskPhone(c.getPhone()), c.getAccountNumber());
    }

    /**
     * Adds money to a customer's DeenWallet balance. No fee. The amount is first taken from the sender (an admin's wallet, or the free money of
     * the main account for a super admin) and written as a PENDING row in ONE database transaction; then the same amount is moved at Monime from the
     * main account to the customer wallet account (idempotent key "cust-xfer-{id}"); only when Monime confirms it is the customer's balance credited.
     * A definite refusal gives an admin's money back. An unclear answer is retried with the same key by WalletReconcileJob, so it can never be sent twice.
     * requestId makes a double tap or a retry return the first result.
     */
    public Summary sendToCustomer(User me, String to, BigDecimal amount, String note, String pin, String requestId) {
        requireAdminRole(me);
        safety.requireOpenForAdmins();
        verifyPin(me, pin);
        final long minor = toMinor(amount);
        requireWithinSingleLimit(me, minor);
        final String rid = requestId == null ? "" : requestId.trim();
        if (!rid.matches("[A-Za-z0-9-]{8,64}")) throw new IllegalArgumentException("Please close this window and try again.");
        if (!monimeApi.configured() || customerWallet.walletAccountId().isEmpty()
                || monimeApi.accountId().trim().equals(customerWallet.walletAccountId())) {
            throw new IllegalStateException("Sending to customers is not set up on the server yet.");
        }
        final User customer = customerWallet.findCustomerByNumber(to);
        customerWallet.requireRoomToReceive(customer.getId(), minor);
        String n = note == null ? "" : note.replaceAll("[\\p{Cntrl}<>]", " ").trim();
        if (n.length() > 150) n = n.substring(0, 150);
        final String cleanNote = n;
        final boolean isSuper = isSuper(me);
        final long monime = monimeApi.availableBalance(true);
        final long agentsFree = agentsFreeOrZero(true);
        final UUID id = UUID.randomUUID();
        final AtomicBoolean duplicate = new AtomicBoolean(false);

        tx.executeWithoutResult(st -> {
            lockPlatform();
            long same = ((Number) em.createNativeQuery("SELECT COUNT(*) FROM wallet_customer_transfers WHERE sender_id = :s AND request_id = :r")
                    .setParameter("s", me.getId()).setParameter("r", rid).getSingleResult()).longValue();
            if (same > 0) { duplicate.set(true); return; }
            long usedToday = ((Number) em.createNativeQuery("SELECT COALESCE(SUM(amount_value), 0) FROM wallet_customer_transfers "
                    + "WHERE sender_id = :u AND created_at > now() - interval '24 hours' AND status <> 'FAILED'")
                    .setParameter("u", me.getId()).getSingleResult()).longValue();
            if (usedToday + minor > safety.maxDailyMinor()) {
                safety.alertOnce("custdaily:" + me.getId(), "WALLET_LIMIT", "Sending limit reached",
                        me.getFullName() + " tried to send " + money(minor) + " to a customer and would go over the 24-hour limit of "
                                + money(safety.maxDailyMinor()) + ".");
                throw new IllegalArgumentException("This would go over the 24-hour limit of " + money(safety.maxDailyMinor())
                        + " (already used " + money(usedToday) + "). Try again later.");
            }
            if (isSuper) {
                long held = heldInMainTx(agentsFree);
                long pending = scalarTx(MAIN_PENDING_SQL);
                long free = monime - held - pending;
                if (minor > free) {
                    throw new IllegalArgumentException("Not enough free money to send " + money(minor) + ". Available: " + money(Math.max(0, free))
                            + " (the rest is held for admin wallets or already on its way out).");
                }
            } else {
                ensureWallet(me.getId());
                long balance = lockedBalance(me.getId());
                if (minor > balance) throw new IllegalArgumentException("Your wallet balance is " + money(balance) + ".");
                long pendingNow = scalarTx(MAIN_PENDING_SQL);
                if (minor > monime - pendingNow) {
                    throw new IllegalStateException("The payment account is busy or short right now. Please try again in a minute, or contact the super admin.");
                }
                long after = balance - minor;
                em.createNativeQuery("UPDATE admin_wallets SET balance_value = :b, updated_at = now() WHERE user_id = :u")
                        .setParameter("b", after).setParameter("u", me.getId()).executeUpdate();
                String line = "To " + customer.getFullName() + (cleanNote.isEmpty() ? "" : " - " + cleanNote);
                insertEntry(me.getId(), "CUSTOMER_XFER", minor, after, line.length() > 300 ? line.substring(0, 300) : line,
                        customer.getId(), customer.getFullName().length() > 150 ? customer.getFullName().substring(0, 150) : customer.getFullName(), null, me.getId());
            }
            Map<String, Object> t = new LinkedHashMap<>();
            t.put("id", id);
            t.put("sender_id", me.getId());
            t.put("customer_id", customer.getId());
            t.put("amount_value", minor);
            t.put("note", cleanNote.isEmpty() ? null : cleanNote);
            t.put("request_id", rid);
            insertRow("wallet_customer_transfers", t);
        });
        if (duplicate.get()) return summary(me);
        log.info("Wallet: {} sends {} to customer {} (ref {})", me.getEmail(), money(minor), customer.getId(), refOf(id));
        safety.alert("WALLET_CUSTOMER_TRANSFER", "Money sent to a customer", me.getFullName() + " sent " + money(minor)
                + " to the DeenWallet balance of " + customer.getFullName() + ".");
        audit.record(me, "WALLET", "WALLET_CUSTOMER_TRANSFER", "Sent " + money(minor) + " to a customer's DeenWallet balance", customer.getId(),
                customer.getFullName(), cleanNote.isEmpty() ? null : cleanNote, "Ref " + refOf(id));
        finishCustomerTransferFast(id);
        return summary(me);
    }

    public record CashInQuote(long amountMinor, long feeMinor, long customerGetsMinor, long commissionMinor) { }

    /** What a cash in of this amount means: the fee DeenWallet keeps, what the customer receives and the agent's commission (never more than the fee). */
    public static CashInQuote quoteCashIn(long minor) {
        long fee = BigDecimal.valueOf(minor).multiply(com.glr.deenwallet.settings.PlatformSettings.fraction(com.glr.deenwallet.settings.PlatformSettings.CASHIN_FEE))
                .setScale(0, java.math.RoundingMode.HALF_UP).longValueExact();
        long c = BigDecimal.valueOf(minor).multiply(com.glr.deenwallet.settings.PlatformSettings.fraction(com.glr.deenwallet.settings.PlatformSettings.CASHIN_AGENT))
                .setScale(0, java.math.RoundingMode.HALF_UP).longValueExact();
        return new CashInQuote(minor, fee, minor - fee, Math.max(0L, Math.min(c, fee)));
    }

    /** Shows who a phone number or 9-digit account number belongs to, so the agent can check before taking the cash. */
    public CustomerTarget lookupCustomerForCashIn(User me, String to) {
        if (me == null || !"AGENT".equals(me.getRole())) throw new IllegalArgumentException("Only agents can do a cash in.");
        requireApprovedAgent(me.getId());
        User c = customerWallet.findCustomerByNumber(to);
        return new CustomerTarget(c.getFullName(), maskPhone(c.getPhone()), c.getAccountNumber());
    }

    /**
     * An agent takes cash from a customer and adds it to the customer's DeenWallet balance. The agent's wallet is debited the full cash amount and a PENDING
     * transfer (amount less the fee) is written in ONE transaction under the platform lock; the money then moves at Monime from the agents account to the
     * customer wallet account (idempotent key "cust-xfer-{id}") and only when Monime confirms is the customer credited and the agent's commission paid.
     * A definite refusal gives the agent the full amount back. requestId makes a double tap or a retry return the first result.
     */
    public Map<String, Object> cashIn(User me, String to, BigDecimal amount, String pin, String requestId) {
        if (me == null || !"AGENT".equals(me.getRole())) throw new IllegalArgumentException("Only agents can do a cash in.");
        requireApprovedAgent(me.getId());
        safety.requireOpenForAdmins();
        User fresh = users.findById(me.getId()).orElseThrow(() -> new IllegalArgumentException("Agent account not found."));
        if (fresh.getPinHash() == null || fresh.getPinHash().isEmpty()) throw new IllegalArgumentException("Create your PIN first.");
        verifyPin(me, pin);
        final long minor = toMinor(amount);
        final long min = com.glr.deenwallet.settings.PlatformSettings.minor(com.glr.deenwallet.settings.PlatformSettings.CASHIN_MIN);
        final long max = com.glr.deenwallet.settings.PlatformSettings.minor(com.glr.deenwallet.settings.PlatformSettings.CASHIN_MAX);
        if (minor < min) throw new IllegalArgumentException("The smallest cash in is " + money(min) + ".");
        if (minor > max) throw new IllegalArgumentException("The largest cash in is " + money(max) + ".");
        requireWithinSingleLimit(me, minor);
        final String rid = requestId == null ? "" : requestId.trim();
        if (!rid.matches("[A-Za-z0-9-]{8,64}")) throw new IllegalArgumentException("Please close this window and try again.");
        if (!monimeApi.agentConfigured() || customerWallet.walletAccountId().isEmpty()
                || monimeApi.agentAccountId().equals(customerWallet.walletAccountId())) {
            throw new IllegalStateException("Cash in is not available yet. Please try again later.");
        }
        final User customer = customerWallet.findCustomerByNumber(to);
        if (customer.getId().equals(me.getId())) throw new IllegalArgumentException("You cannot cash in to your own account.");
        final CashInQuote q = quoteCashIn(minor);
        if (q.customerGetsMinor() < MIN_MINOR) throw new IllegalArgumentException("This amount is too small after the fee.");
        customerWallet.requireRoomToReceive(customer.getId(), q.customerGetsMinor());
        @SuppressWarnings("unchecked")
        List<Object> shopRows = em.createNativeQuery("SELECT shop_name FROM agent_profiles WHERE user_id = :u").setParameter("u", me.getId()).getResultList();
        String shopName = shopRows.isEmpty() ? "" : String.valueOf(shopRows.get(0)).replaceAll("[\\p{Cntrl}<>]", " ").trim();
        String n = "Cash in" + (shopName.isEmpty() ? "" : " at " + shopName);
        final String note = n.length() > 150 ? n.substring(0, 150) : n;
        final long agentsAvail = monimeApi.agentAvailableBalance(true);
        final UUID id = UUID.randomUUID();
        final AtomicBoolean duplicate = new AtomicBoolean(false);

        tx.executeWithoutResult(st -> {
            lockPlatform();
            long same = ((Number) em.createNativeQuery("SELECT COUNT(*) FROM wallet_customer_transfers WHERE sender_id = :s AND request_id = :r")
                    .setParameter("s", me.getId()).setParameter("r", rid).getSingleResult()).longValue();
            if (same > 0) { duplicate.set(true); return; }
            long usedToday = ((Number) em.createNativeQuery("SELECT COALESCE(SUM(amount_value + fee_value), 0) FROM wallet_customer_transfers "
                    + "WHERE sender_id = :u AND created_at > now() - interval '24 hours' AND status <> 'FAILED'")
                    .setParameter("u", me.getId()).getSingleResult()).longValue();
            if (usedToday + minor > safety.maxDailyMinor()) {
                safety.alertOnce("custdaily:" + me.getId(), "WALLET_LIMIT", "Sending limit reached",
                        me.getFullName() + " (agent) tried a cash in of " + money(minor) + " and would go over the 24-hour limit of " + money(safety.maxDailyMinor()) + ".");
                throw new IllegalArgumentException("This would go over the 24-hour limit of " + money(safety.maxDailyMinor())
                        + " (already used " + money(usedToday) + "). Try again later.");
            }
            ensureWallet(me.getId());
            long balance = lockedBalance(me.getId());
            if (minor > balance) {
                throw new IllegalArgumentException("Your wallet balance is " + money(balance) + ". You need at least " + money(minor) + " to do this cash in. Ask for float to be added.");
            }
            long pendingNow = scalarTx(AGENTS_PENDING_SQL);
            if (q.customerGetsMinor() > agentsAvail - pendingNow) {
                safety.alertOnce("agentfund", "AGENT_ACCOUNT_SHORT", "Agents account needs money",
                        "An agent tried a cash in of " + money(minor) + " but the agents account has only " + money(Math.max(0, agentsAvail - pendingNow))
                                + " free. Move money from the main account to the agents account (Wallet > Move money).");
                throw new IllegalStateException("Cash in is busy right now. Please try again in a little while.");
            }
            long after = balance - minor;
            em.createNativeQuery("UPDATE admin_wallets SET balance_value = :b, updated_at = now() WHERE user_id = :u")
                    .setParameter("b", after).setParameter("u", me.getId()).executeUpdate();
            String cname = customer.getFullName().length() > 150 ? customer.getFullName().substring(0, 150) : customer.getFullName();
            insertEntry(me.getId(), "CASHIN", minor, after, "Cash in for " + cname, customer.getId(), cname, null, me.getId());
            Map<String, Object> t = new LinkedHashMap<>();
            t.put("id", id);
            t.put("sender_id", me.getId());
            t.put("customer_id", customer.getId());
            t.put("amount_value", q.customerGetsMinor());
            t.put("note", note);
            t.put("request_id", rid);
            t.put("account", "AGENTS");
            t.put("kind", "CASHIN");
            t.put("fee_value", q.feeMinor());
            t.put("commission_value", q.commissionMinor());
            insertRow("wallet_customer_transfers", t);
        });
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("customerName", customer.getFullName());
        out.put("amountMinor", minor);
        out.put("feeMinor", q.feeMinor());
        out.put("customerGetsMinor", q.customerGetsMinor());
        out.put("commissionMinor", q.commissionMinor());
        if (duplicate.get()) return out;
        log.info("Wallet: agent {} cash in {} for customer {} (ref {})", me.getEmail(), money(minor), customer.getId(), refOf(id));
        audit.record(me, "WALLET", "AGENT_CASHIN", "Agent cash in of " + money(minor) + " to a customer's DeenWallet balance", customer.getId(),
                customer.getFullName(), note, "Ref " + refOf(id));
        finishCustomerTransferFast(id);
        return out;
    }

    private static final java.util.concurrent.ExecutorService FAST = java.util.concurrent.Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "wallet-fast");
        t.setDaemon(true);
        return t;
    });

    /**
     * Sends a customer transfer right away in the background and asks Monime for the result every second for up to 20 seconds,
     * so the customer is credited in seconds instead of at the next 30-second run. The same idempotent steps as the scheduled run,
     * so running both can never pay twice. The scheduled run still finishes anything left over.
     */
    void finishCustomerTransferFast(UUID id) {
        FAST.execute(() -> {
            try {
                sendCustomerTransfer(id);
                for (int i = 0; i < 20 && openStatus("wallet_customer_transfers", id); i++) {
                    Thread.sleep(1000);
                    reconcileCustomerTransfer(id);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (RuntimeException e) {
                log.warn("Wallet: fast finish of customer transfer {} failed (the scheduled run will retry): {}", id, e.toString());
            }
        });
    }

    /** Same idea for a withdrawal: submit now, then check the payout every 2 seconds for up to 30 seconds. */
    void finishWithdrawalFast(UUID id) {
        FAST.execute(() -> {
            try {
                submit(id);
                for (int i = 0; i < 15 && openStatus("wallet_withdrawals", id); i++) {
                    Thread.sleep(2000);
                    reconcile(id);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (RuntimeException e) {
                log.warn("Wallet: fast finish of withdrawal {} failed (the scheduled run will retry): {}", id, e.toString());
            }
        });
    }

    @SuppressWarnings("unchecked")
    private boolean openStatus(String table, UUID id) {
        List<Object> rows = em.createNativeQuery("SELECT status FROM " + table + " WHERE id = :id").setParameter("id", id).getResultList();
        return !rows.isEmpty() && "PENDING".equals(String.valueOf(rows.get(0)));
    }

    @SuppressWarnings("unchecked")
    long agentBalanceMinor(UUID userId) {
        List<Object> b = em.createNativeQuery("SELECT balance_value FROM admin_wallets WHERE user_id = :u").setParameter("u", userId).getResultList();
        return b.isEmpty() ? 0L : ((Number) b.get(0)).longValue();
    }

    /**
     * A WAEC pin sale by an agent: takes the price charged from the agent's wallet, then gives the agent's commission straight back (two lines in their history).
     * MUST run inside the caller's database transaction. Refuses when the wallet cannot cover the price.
     */
    public void debitAgentForWaec(UUID agentId, long grossMinor, long commissionMinor, String note) {
        safety.requireOpenForCustomers();
        debitAgentSale(agentId, grossMinor, commissionMinor, "WAEC_SALE", "WAEC_COMMISSION", note, "Commission on WAEC pins");
    }

    /** Money an agent sends abroad for a customer: the total collected leaves the wallet and the agent's commission comes straight back. Same rules as a WAEC sale. */
    public void debitAgentForAbroad(UUID agentId, long totalMinor, long commissionMinor, String note) {
        safety.requireOpenForCustomers();
        debitAgentSale(agentId, totalMinor, commissionMinor, "ABROAD_SEND", "ABROAD_COMMISSION", note, "Commission on money sent abroad");
    }

    /** A transfer abroad that could not be delivered: gives back what the agent paid (the total collected, less the commission he never keeps). */
    public void refundAgentForAbroad(UUID agentId, long netMinor, String note) {
        if (netMinor <= 0) return;
        long after = credit(agentId, netMinor);
        insertEntry(agentId, "ABROAD_REFUND", netMinor, after, note, null, null, null, null);
    }

    private void debitAgentSale(UUID agentId, long grossMinor, long commissionMinor, String saleKind, String commissionKind, String note, String commissionNote) {
        if (grossMinor <= 0 || commissionMinor < 0 || commissionMinor > grossMinor) throw new IllegalArgumentException("Invalid sale amount.");
        ensureWallet(agentId);
        long balance = lockedBalance(agentId);
        if (grossMinor > balance) {
            throw new IllegalArgumentException("Your wallet balance is " + money(balance) + ". You need at least " + money(grossMinor) + " for this sale. Ask for float to be added.");
        }
        long afterDebit = balance - grossMinor;
        em.createNativeQuery("UPDATE admin_wallets SET balance_value = :b, updated_at = now() WHERE user_id = :u")
                .setParameter("b", afterDebit).setParameter("u", agentId).executeUpdate();
        insertEntry(agentId, saleKind, grossMinor, afterDebit, note, null, null, null, agentId);
        if (commissionMinor > 0) {
            long after = credit(agentId, commissionMinor);
            insertEntry(agentId, commissionKind, commissionMinor, after, commissionNote, null, null, null, null);
        }
    }

    /** Emails an agent a short notice about something that happened on their account. Never throws. */
    public void notifyAgent(UUID agentId, String title, String intro, String[][] rows) {
        agentNotice(agentId, title, intro, rows);
    }

    /** Only the in-app notice (no email), for events the owner only needs to see in the app. */
    public void notifyAgentInApp(UUID agentId, String title, String intro, String[][] rows) {
        inAppNotice(agentId, title, intro, rows);
    }

    /** Email alert to an agent about one of their transactions. Never breaks the transaction. */
    void agentNotice(UUID agentId, String title, String intro, String[][] rows) {
        try {
            User u = users.findById(agentId).orElse(null);
            if (u == null || !"AGENT".equals(u.getRole())) return;
            inAppNotice(agentId, title, intro, rows);
            emails.sendAgentNoticeEmail(u, title, intro, rows);
        } catch (RuntimeException e) {
            log.warn("Wallet: could not queue the agent email '{}': {}", title, e.toString());
        }
    }

    /** The same notice in the agent's Notifications section (the notifications table the customer app also uses). Never breaks the caller. */
    void inAppNotice(UUID userId, String title, String intro, String[][] rows) {
        try {
            StringBuilder sb = new StringBuilder(intro == null ? "" : intro);
            if (rows != null && rows.length > 0) {
                sb.append("\n");
                for (int i = 0; i < rows.length; i++) {
                    if (rows[i] == null || rows[i].length < 2 || rows[i][1] == null) continue;
                    sb.append(i == 0 ? "" : " | ").append(rows[i][0]).append(": ").append(rows[i][1]);
                }
            }
            String msg = sb.length() > 1900 ? sb.substring(0, 1900) : sb.toString();
            String ttl = title != null && title.length() > 190 ? title.substring(0, 190) : title;
            tx.executeWithoutResult(s -> em.createNativeQuery("INSERT INTO notifications (id, user_id, type, title, message, is_read, created_at) VALUES (:id, :u, 'AGENT', :t, :m, false, now())")
                    .setParameter("id", UUID.randomUUID()).setParameter("u", userId).setParameter("t", ttl).setParameter("m", msg).executeUpdate());
        } catch (RuntimeException e) {
            log.warn("Wallet: could not save the in-app notice '{}': {}", title, e.toString());
        }
    }

    @SuppressWarnings("unchecked")
    private void notifyAgentCashIn(UUID id, boolean ok) {
        try {
            List<Object[]> rows = em.createNativeQuery(
                    "SELECT sender_id, customer_id, amount_value, fee_value, commission_value, kind FROM wallet_customer_transfers WHERE id = :id")
                    .setParameter("id", id).getResultList();
            if (rows.isEmpty()) return;
            Object[] r = rows.get(0);
            if (!"CASHIN".equals(r[5])) return;
            UUID agent = (UUID) r[0];
            String cust = users.findById((UUID) r[1]).map(User::getFullName).orElse("the customer");
            long got = ((Number) r[2]).longValue();
            long fee = r[3] == null ? 0L : ((Number) r[3]).longValue();
            long com = r[4] == null ? 0L : ((Number) r[4]).longValue();
            if (ok) {
                agentNotice(agent, "Cash in completed", "The cash in was added to the customer's DeenWallet balance.", new String[][] {
                        {"Reference", refOf(id)}, {"Customer", cust}, {"Cash received", money(got + fee)},
                        {"Fee", fee == 0 ? "Free" : money(fee)}, {"Customer received", money(got)},
                        {"Your commission", money(com)}, {"Wallet balance", money(agentBalanceMinor(agent))}});
            } else {
                agentNotice(agent, "Cash in failed", "The cash in did not go through and the money was returned to your wallet.", new String[][] {
                        {"Reference", refOf(id)}, {"Customer", cust}, {"Returned to you", money(got + fee)},
                        {"Wallet balance", money(agentBalanceMinor(agent))}});
            }
        } catch (RuntimeException e) {
            log.warn("Wallet: could not prepare the cash in email for {}: {}", id, e.toString());
        }
    }

    /** Sends one PENDING customer transfer to Monime (idempotent). Safe to call again for the same id. */
    void sendCustomerTransfer(UUID id) {
        @SuppressWarnings("unchecked")
        List<Object[]> rows = em.createNativeQuery(
                "SELECT status, amount_value, monime_transfer_id, account FROM wallet_customer_transfers WHERE id = :id")
                .setParameter("id", id).getResultList();
        if (rows.isEmpty()) return;
        Object[] r = rows.get(0);
        if (!"PENDING".equals(r[0]) || r[2] != null) return;
        if (safety.isFrozen()) return;   // frozen: stays PENDING and is sent after a super admin resumes
        final String dst = customerWallet.walletAccountId();
        final String srcKey = r[3] == null ? "MAIN" : String.valueOf(r[3]);
        if (!acctConfigured(srcKey) || dst.isEmpty()) {
            log.warn("Wallet: customer transfer {} cannot be sent because an account is not set up; it stays pending", id);
            return;
        }
        final long amount = ((Number) r[1]).longValue();
        tx.executeWithoutResult(st -> em.createNativeQuery(
                "UPDATE wallet_customer_transfers SET attempts = attempts + 1, updated_at = now() WHERE id = :id")
                .setParameter("id", id).executeUpdate());
        try {
            com.glr.deenwallet.monime.InternalTransferResult t = monimeClient.createInternalTransfer(
                    com.glr.deenwallet.monime.CreateInternalTransferRequest.of(new Money(CURRENCY, amount), acctId(srcKey), dst,
                            "DeenWallet Transfer to customer " + refOf(id)), "cust-xfer-" + id);
            if (t == null || t.id() == null || t.id().isBlank()) {
                log.warn("Wallet: Monime returned no transfer id for customer transfer {}; will retry with the same key", id);
                return;
            }
            applyCustomerTransferStatus(id, t);
        } catch (ResourceAccessException e) {
            log.warn("Wallet: customer transfer {} timed out; will retry with the same key", id);
        } catch (RestClientResponseException e) {
            int s = e.getStatusCode().value();
            if (s == 429 || s == 408 || s == 409 || s >= 500) {
                log.warn("Wallet: customer transfer {} got HTTP {} from Monime; will retry with the same key", id, s);
                return;
            }
            String body = e.getResponseBodyAsString();
            if (body != null && body.length() > 200) body = body.substring(0, 200);
            log.error("Wallet: Monime rejected customer transfer {} (HTTP {}): {}", id, s, body);
            failCustomerTransfer(id, "The payment provider rejected this transfer (HTTP " + s + ").");
        }
    }

    private void applyCustomerTransferStatus(UUID id, com.glr.deenwallet.monime.InternalTransferResult t) {
        tx.executeWithoutResult(st -> em.createNativeQuery(
                "UPDATE wallet_customer_transfers SET monime_transfer_id = :m, updated_at = now() WHERE id = :id AND monime_transfer_id IS NULL")
                .setParameter("m", t.id()).setParameter("id", id).executeUpdate());
        String s = t.status() == null ? "" : t.status();
        if ("completed".equalsIgnoreCase(s)) {
            completeCustomerTransfer(id);
        } else if ("failed".equalsIgnoreCase(s)) {
            String reason = t.failureDetail() != null && t.failureDetail().message() != null
                    ? t.failureDetail().message() : "The payment provider could not complete this transfer.";
            failCustomerTransfer(id, reason.length() > 450 ? reason.substring(0, 450) : reason);
        }
    }

    /** Money reached the customer wallet account: credit the customer's balance, once. The credit and the COMPLETED mark commit together. */
    private void completeCustomerTransfer(UUID id) {
        final Object[][] done = new Object[1][];
        tx.executeWithoutResult(st -> {
            @SuppressWarnings("unchecked")
            List<Object[]> rows = em.createNativeQuery(
                    "SELECT status, sender_id, customer_id, amount_value, note, commission_value, kind FROM wallet_customer_transfers WHERE id = :id FOR UPDATE")
                    .setParameter("id", id).getResultList();
            if (rows.isEmpty()) return;
            Object[] r = rows.get(0);
            if (!"PENDING".equals(r[0]) && !"REVIEW".equals(r[0])) return;
            customerWallet.creditFromAdmin((UUID) r[2], id, ((Number) r[3]).longValue(), (String) r[4]);
            long commission = r[5] == null ? 0L : ((Number) r[5]).longValue();
            if (commission > 0 && "CASHIN".equals(r[6])) {
                UUID agent = (UUID) r[1];
                ensureWallet(agent);
                lockedBalance(agent);
                long afterC = credit(agent, commission);
                String cn = users.findById((UUID) r[2]).map(User::getFullName).orElse(null);
                insertEntry(agent, "CASHIN_COMMISSION", commission, afterC, "Commission on a cash in", (UUID) r[2],
                        cn == null ? null : (cn.length() > 150 ? cn.substring(0, 150) : cn), null, null);
            }
            em.createNativeQuery("UPDATE wallet_customer_transfers SET status = 'COMPLETED', failure_reason = NULL, completed_at = now(), updated_at = now() WHERE id = :id")
                    .setParameter("id", id).executeUpdate();
            done[0] = r;
        });
        if (done[0] != null) {
            Object[] r = done[0];
            customerWallet.notifyFromAdmin((UUID) r[2], ((Number) r[3]).longValue(), (String) r[4]);
            notifyAgentCashIn(id, true);
            try {
                users.findById((UUID) r[1]).ifPresent(u -> log.info("Wallet: customer transfer {} from {} completed", refOf(id), u.getEmail()));
            } catch (RuntimeException ignored) {
                // only a log line
            }
        }
    }

    /** Definite failure: nothing reached the customer. An admin's money goes back to the admin's wallet. Safe to run twice. */
    private void failCustomerTransfer(UUID id, String reason) {
        final AtomicBoolean changed = new AtomicBoolean(false);
        tx.executeWithoutResult(st -> {
            @SuppressWarnings("unchecked")
            List<Object[]> rows = em.createNativeQuery(
                    "SELECT t.status, t.sender_id, t.amount_value, u.role, t.fee_value, t.kind FROM wallet_customer_transfers t LEFT JOIN users u ON u.id = t.sender_id WHERE t.id = :id FOR UPDATE OF t")
                    .setParameter("id", id).getResultList();
            if (rows.isEmpty()) return;
            Object[] r = rows.get(0);
            if (!"PENDING".equals(r[0]) && !"REVIEW".equals(r[0])) return;
            em.createNativeQuery("UPDATE wallet_customer_transfers SET status = 'FAILED', failure_reason = :r, updated_at = now() WHERE id = :id")
                    .setParameter("r", reason).setParameter("id", id).executeUpdate();
            changed.set(true);
            if ("ADMIN".equals(r[3]) || "AGENT".equals(r[3])) {
                UUID owner = (UUID) r[1];
                boolean cashIn = "CASHIN".equals(r[5]);
                long amount = ((Number) r[2]).longValue() + (cashIn && r[4] != null ? ((Number) r[4]).longValue() : 0L);
                ensureWallet(owner);
                lockedBalance(owner);
                long after = credit(owner, amount);
                insertEntry(owner, cashIn ? "CASHIN_REVERSAL" : "CUSTOMER_XFER_REVERSAL", amount, after,
                        cashIn ? "Cash in failed - money returned" : "Transfer to a customer failed - money returned", null, null, null, null);
            }
        });
        if (changed.get()) {
            safety.alert("WALLET_CUSTOMER_TRANSFER_FAILED", "Transfer to a customer failed", "A transfer to a customer (" + refOf(id)
                    + ") did not go through. Nothing was added to the customer. " + (reason == null ? "" : reason));
            notifyAgentCashIn(id, false);
        }
    }

    /** Checks Monime for the real outcome of one open customer transfer. Called by WalletReconcileJob. */
    void reconcileCustomerTransfer(UUID id) {
        @SuppressWarnings("unchecked")
        List<Object[]> rows = em.createNativeQuery(
                "SELECT status, monime_transfer_id, attempts, created_at FROM wallet_customer_transfers WHERE id = :id")
                .setParameter("id", id).getResultList();
        if (rows.isEmpty()) return;
        Object[] r = rows.get(0);
        if (!"PENDING".equals(r[0]) && !"REVIEW".equals(r[0])) return;
        String transferId = (String) r[1];
        if (transferId == null) {
            if (!"PENDING".equals(r[0])) return;
            Instant created = instant(r[3]);
            if (created != null && created.plusSeconds(45).isAfter(Instant.now())) return;
            if (((Number) r[2]).intValue() >= 12) {
                tx.executeWithoutResult(st -> em.createNativeQuery(
                        "UPDATE wallet_customer_transfers SET status = 'REVIEW', failure_reason = :r, updated_at = now() WHERE id = :id AND status = 'PENDING'")
                        .setParameter("r", "The payment service did not confirm this transfer after several tries. Check the Monime dashboard before trying again.")
                        .setParameter("id", id).executeUpdate());
                safety.alertOnce("cust-xfer:" + id, "WALLET_CUSTOMER_TRANSFER_REVIEW", "Transfer to a customer needs a check",
                        "A transfer to a customer (" + refOf(id) + ") was not confirmed by Monime. Look in the Monime dashboard to see whether it happened.");
                return;
            }
            sendCustomerTransfer(id);
            return;
        }
        try {
            com.glr.deenwallet.monime.InternalTransferResult t = monimeClient.getInternalTransfer(transferId);
            if (t != null) applyCustomerTransferStatus(id, t);
        } catch (RuntimeException e) {
            log.warn("Wallet: could not read internal transfer {} for customer transfer {}: {}", transferId, id, e.toString());
        }
    }

    @SuppressWarnings("unchecked")
    List<UUID> openCustomerTransferIds() {
        List<Object> rows = em.createNativeQuery(
                "SELECT id FROM wallet_customer_transfers WHERE status = 'PENDING' OR (status = 'REVIEW' AND monime_transfer_id IS NOT NULL) "
                        + "ORDER BY created_at LIMIT 50").getResultList();
        List<UUID> out = new ArrayList<>();
        for (Object r : rows) out.add((UUID) r);
        return out;
    }

    // Move money between the main and WAEC accounts (super admin)
    private static String accountName(String key) {
        return "WAEC".equals(key) ? "WAEC pin account" : "AGENTS".equals(key) ? "agents account" : "main account";
    }

    /**
     * Moves money inside Monime between the main account and the WAEC pin account. A PENDING row is written first
     * (and counted as money already promised out of the source account), then Monime is called with the fixed
     * idempotency key "acct-xfer-{id}". WalletReconcileJob finishes any move whose first answer was not final.
     */
    public Summary moveBetweenAccounts(User me, String from, String to, BigDecimal amount, String pin) {
        requireSuper(me);
        safety.requireOpenForAdmins();
        verifyPin(me, pin);
        long minor = toMinor(amount);
        final String fromKey = accountKey(from);
        final String toKey = to == null || to.isBlank() ? ("MAIN".equals(fromKey) ? "WAEC" : "MAIN") : accountKey(to);
        if (fromKey.equals(toKey) || (!"MAIN".equals(fromKey) && !"MAIN".equals(toKey))) {
            throw new IllegalArgumentException("Money can only be moved between the main account and one other account.");
        }
        if (!acctConfigured(fromKey) || !acctConfigured(toKey)) {
            throw new IllegalStateException("Both payment accounts must be set up on the server first.");
        }
        if (acctId(fromKey).trim().equals(acctId(toKey).trim())) {
            throw new IllegalStateException("The " + accountName(fromKey) + " and the " + accountName(toKey) + " are the same account. Check the server settings.");
        }
        final long source = acctBalance(fromKey, true);
        final long agentsFree = "MAIN".equals(fromKey) ? agentsFreeOrZero(true) : 0L;
        final UUID id = UUID.randomUUID();

        tx.executeWithoutResult(st -> {
            lockPlatform();
            long free;
            if ("MAIN".equals(fromKey)) free = source - heldInMainTx(agentsFree) - scalarTx(MAIN_PENDING_SQL);
            else if ("WAEC".equals(fromKey)) free = source - scalarTx(WAEC_PENDING_SQL);
            else free = source - scalarTx(AGENTS_PENDING_SQL) - scalarTx(AGENT_OWED_SQL);
            if (minor > free) {
                throw new IllegalArgumentException("Not enough free money in the " + accountName(fromKey) + ". Available to move: "
                        + money(Math.max(0, free)) + ("MAIN".equals(fromKey) ? " (the rest is held for admin wallets or already on its way out)."
                        : "AGENTS".equals(fromKey) ? " (the rest is owed to agents or already on its way out)." : "."));
            }
            Map<String, Object> t = new LinkedHashMap<>();
            t.put("id", id);
            t.put("from_account", fromKey);
            t.put("to_account", toKey);
            t.put("amount_value", minor);
            t.put("created_by", me.getId());
            insertRow("wallet_account_transfers", t);
        });
        log.info("Wallet: {} moves {} from the {} to the {} (ref {})", me.getEmail(), money(minor), accountName(fromKey), accountName(toKey), id);
        audit.record(me, "WALLET", "WALLET_ACCOUNT_MOVE", "Moved " + money(minor) + " from the " + accountName(fromKey) + " to the " + accountName(toKey),
                null, null, "Ref " + refOf(id), null);
        safety.alert("WALLET_ACCOUNT_MOVE", "Money moved between accounts", me.getFullName() + " moved " + money(minor)
                + " from the " + accountName(fromKey) + " to the " + accountName(toKey) + ".");
        sendAccountTransfer(id);
        return summary(me);
    }

    /**
     * Keeps the agents account able to pay what agents are owed. When it falls short, the
     * missing money is moved in from the main account's free money (never money held for admin wallets). It is an
     * ordinary account move: written under the platform lock, counted as money on its way, sent with a fixed key.
     * Called every 30 seconds by WalletReconcileJob.
     */
    void topUpAgentsAccount() {
        if (!monimeApi.agentConfigured() || !monimeApi.configured() || safety.isFrozen()) return;
        if (monimeApi.agentAccountId().trim().equals(monimeApi.accountId().trim())) return;
        if (scalar(AGENT_OWED_SQL) <= 0) return;
        final long mainAvail;
        final long agentsAvail;
        try {
            mainAvail = monimeApi.availableBalance(true);
            agentsAvail = monimeApi.agentAvailableBalance(true);
        } catch (IllegalStateException e) {
            log.warn("Wallet: agents account top-up skipped, a balance could not be read: {}", e.getMessage());
            return;
        }
        final UUID id = UUID.randomUUID();
        final AtomicLong moved = new AtomicLong();
        final AtomicBoolean mainShort = new AtomicBoolean(false);
        tx.executeWithoutResult(st -> {
            lockPlatform();
            long owed = scalarTx(AGENT_OWED_SQL);
            long target = owed;
            long incoming = scalarTx("SELECT COALESCE(SUM(amount_value), 0) FROM wallet_account_transfers WHERE status IN ('PENDING', 'REVIEW') AND to_account = 'AGENTS'");
            long have = agentsAvail - scalarTx(AGENTS_PENDING_SQL) + incoming;
            long shortfall = target - have;
            if (shortfall < MIN_MINOR) return;
            long mainFree = mainAvail - scalarTx(NON_AGENT_HELD_SQL) - scalarTx(MAIN_PENDING_SQL);
            long amount = Math.min(shortfall, mainFree);
            if (amount < MIN_MINOR) {
                mainShort.set(true);
                return;
            }
            Map<String, Object> t = new LinkedHashMap<>();
            t.put("id", id);
            t.put("from_account", "MAIN");
            t.put("to_account", "AGENTS");
            t.put("amount_value", amount);
            t.put("created_by", new UUID(0L, 0L));
            insertRow("wallet_account_transfers", t);
            moved.set(amount);
        });
        if (moved.get() > 0) {
            log.info("Wallet: automatic top-up of the agents account by {} (ref {})", money(moved.get()), refOf(id));
            sendAccountTransfer(id);
        } else if (mainShort.get()) {
            safety.alertOnce("agentfund-main", "AGENT_ACCOUNT_SHORT", "Agents account is short",
                    "Agents are owed more than the agents account holds, and the main account has no free money to top it up. Add money to the main account.");
        }
    }

    /** Sends one PENDING account move to Monime (idempotent). Safe to call again for the same id. */
    void sendAccountTransfer(UUID id) {
        @SuppressWarnings("unchecked")
        List<Object[]> rows = em.createNativeQuery(
                "SELECT status, from_account, amount_value, monime_transfer_id, to_account FROM wallet_account_transfers WHERE id = :id")
                .setParameter("id", id).getResultList();
        if (rows.isEmpty()) return;
        Object[] r = rows.get(0);
        if (!"PENDING".equals(r[0]) || r[3] != null) return;
        if (safety.isFrozen()) return;   // frozen: stays PENDING and is sent after a super admin resumes
        final String fromKey = String.valueOf(r[1]);
        final String toKey = String.valueOf(r[4]);
        if (!acctConfigured(fromKey) || !acctConfigured(toKey)) {
            log.warn("Wallet: account move {} cannot be sent because an account is not set up; it stays pending", id);
            return;
        }
        final String src = acctId(fromKey);
        final String dst = acctId(toKey);
        final long amount = ((Number) r[2]).longValue();
        tx.executeWithoutResult(st -> em.createNativeQuery(
                "UPDATE wallet_account_transfers SET attempts = attempts + 1, updated_at = now() WHERE id = :id")
                .setParameter("id", id).executeUpdate());
        try {
            com.glr.deenwallet.monime.InternalTransferResult t = monimeClient.createInternalTransfer(
                    com.glr.deenwallet.monime.CreateInternalTransferRequest.of(new Money(CURRENCY, amount), src, dst,
                            "DeenWallet Transfer move " + refOf(id)), "acct-xfer-" + id);
            if (t == null || t.id() == null || t.id().isBlank()) {
                log.warn("Wallet: Monime returned no transfer id for account move {}; will retry with the same key", id);
                return;
            }
            applyAccountTransferStatus(id, t);
        } catch (ResourceAccessException e) {
            log.warn("Wallet: account move {} timed out; will retry with the same key", id);
        } catch (RestClientResponseException e) {
            int s = e.getStatusCode().value();
            if (s == 429 || s == 408 || s == 409 || s >= 500) {
                log.warn("Wallet: account move {} got HTTP {} from Monime; will retry with the same key", id, s);
                return;
            }
            String body = e.getResponseBodyAsString();
            if (body != null && body.length() > 200) body = body.substring(0, 200);
            log.error("Wallet: Monime rejected account move {} (HTTP {}): {}", id, s, body);
            finishAccountTransfer(id, "FAILED", "The payment provider rejected this move (HTTP " + s + ").");
        }
    }

    private void applyAccountTransferStatus(UUID id, com.glr.deenwallet.monime.InternalTransferResult t) {
        tx.executeWithoutResult(st -> em.createNativeQuery(
                "UPDATE wallet_account_transfers SET monime_transfer_id = :m, updated_at = now() WHERE id = :id AND monime_transfer_id IS NULL")
                .setParameter("m", t.id()).setParameter("id", id).executeUpdate());
        String s = t.status() == null ? "" : t.status();
        if ("completed".equalsIgnoreCase(s)) {
            finishAccountTransfer(id, "COMPLETED", null);
        } else if ("failed".equalsIgnoreCase(s)) {
            String reason = t.failureDetail() != null && t.failureDetail().message() != null
                    ? t.failureDetail().message() : "The payment provider could not complete this move.";
            finishAccountTransfer(id, "FAILED", reason.length() > 450 ? reason.substring(0, 450) : reason);
        }
    }

    /** Final state of an account move. Only a PENDING or REVIEW row changes, so running it twice is harmless. */
    private void finishAccountTransfer(UUID id, String status, String reason) {
        final String sql = "UPDATE wallet_account_transfers SET status = :s, failure_reason = " + (reason == null ? "NULL" : ":r")
                + ", updated_at = now()" + ("COMPLETED".equals(status) ? ", completed_at = now()" : "")
                + " WHERE id = :id AND status IN ('PENDING', 'REVIEW')";
        Integer changed = tx.execute(st -> {
            var q = em.createNativeQuery(sql).setParameter("s", status).setParameter("id", id);
            if (reason != null) q.setParameter("r", reason);
            return q.executeUpdate();
        });
        if (changed != null && changed > 0 && "FAILED".equals(status)) {
            safety.alert("WALLET_ACCOUNT_MOVE_FAILED", "Account move failed", "A move of money between the payment accounts failed ("
                    + refOf(id) + "). Nothing was moved. " + (reason == null ? "" : reason));
        }
    }

    /** Checks Monime for the real outcome of one open account move. Called by WalletReconcileJob. */
    void reconcileAccountTransfer(UUID id) {
        @SuppressWarnings("unchecked")
        List<Object[]> rows = em.createNativeQuery(
                "SELECT status, monime_transfer_id, attempts, created_at FROM wallet_account_transfers WHERE id = :id")
                .setParameter("id", id).getResultList();
        if (rows.isEmpty()) return;
        Object[] r = rows.get(0);
        if (!"PENDING".equals(r[0])) return;
        String transferId = (String) r[1];
        if (transferId == null) {
            Instant created = instant(r[3]);
            if (created != null && created.plusSeconds(45).isAfter(Instant.now())) return;
            if (((Number) r[2]).intValue() >= 12) {
                finishAccountTransfer(id, "REVIEW", "The payment service did not confirm this move after several tries. Check the Monime dashboard before trying again.");
                safety.alertOnce("acct-xfer:" + id, "WALLET_ACCOUNT_MOVE_REVIEW", "Account move needs a check",
                        "A move between the payment accounts (" + refOf(id) + ") was not confirmed by Monime. Look in the Monime dashboard to see whether it happened.");
                return;
            }
            sendAccountTransfer(id);
            return;
        }
        try {
            com.glr.deenwallet.monime.InternalTransferResult t = monimeClient.getInternalTransfer(transferId);
            if (t != null) applyAccountTransferStatus(id, t);
        } catch (RuntimeException e) {
            log.warn("Wallet: could not read internal transfer {} for account move {}: {}", transferId, id, e.toString());
        }
    }

    @SuppressWarnings("unchecked")
    List<UUID> openAccountTransferIds() {
        List<Object> rows = em.createNativeQuery(
                "SELECT id FROM wallet_account_transfers WHERE status = 'PENDING' ORDER BY created_at LIMIT 50").getResultList();
        List<UUID> out = new ArrayList<>();
        for (Object r : rows) out.add((UUID) r);
        return out;
    }

    // Withdraw (both roles)
    public Summary withdraw(User me, String method, String providerId, String destination, BigDecimal amount, String pin,
                            boolean saveAccount, String account) {
        if (!isSuper(me) && !"ADMIN".equals(me.getRole())) throw new IllegalArgumentException("Only admins can use the wallet.");
        safety.requireOpenForAdmins();
        verifyPin(me, pin);
        long minor = toMinor(amount);
        requireWithinSingleLimit(me, minor);
        Dest d = resolveDestination(me, method, providerId, destination);
        // account = "waec": a super admin withdraws from the separate WAEC pin account instead of the main one.
        final boolean waec = "waec".equalsIgnoreCase(account);
        final boolean agents = "agents".equalsIgnoreCase(account);
        if ((waec || agents) && !isSuper(me)) throw new IllegalArgumentException("Only a super admin can withdraw from this account.");
        if (agents ? !monimeApi.agentConfigured() : waec ? !monimeApi.waecConfigured() : !monimeApi.configured()) {
            throw new IllegalStateException(agents ? "The agents payment account is not set up on the server."
                    : waec ? "The WAEC payment account is not set up on the server."
                    : "The payment account is not set up on the server.");
        }
        long monime = agents ? monimeApi.agentAvailableBalance(true) : waec ? monimeApi.waecAvailableBalance(true) : monimeApi.availableBalance(true);
        final long agentsFree = !waec && !agents ? agentsFreeOrZero(true) : 0L;
        boolean isSuper = isSuper(me);
        UUID id = UUID.randomUUID();
        // Admin withdrawals are free; only the super admin pays the service fee.
        final long fee = isSuper ? feeOf(minor) : 0L;

        tx.executeWithoutResult(st -> {
            lockPlatform();
            long usedToday = ((Number) em.createNativeQuery(
                    "SELECT COALESCE(SUM(amount_value), 0) FROM wallet_withdrawals WHERE owner_user_id = :u "
                            + "AND created_at > now() - interval '24 hours' AND status <> 'FAILED'")
                    .setParameter("u", me.getId()).getSingleResult()).longValue();
            if (usedToday + minor > safety.maxDailyMinor()) {
                safety.alertOnce("daily:" + me.getId(), "WALLET_LIMIT", "Withdrawal limit reached",
                        me.getFullName() + " tried to withdraw " + money(minor) + " and would go over the 24-hour limit of "
                                + money(safety.maxDailyMinor()) + ".");
                throw new IllegalArgumentException("This would go over the 24-hour withdrawal limit of " + money(safety.maxDailyMinor())
                        + " (already used " + money(usedToday) + "). Try again later.");
            }
            if (isSuper) {
                lockPlatform();
                // Admin wallets are held inside the MAIN account only, so nothing is held back on the WAEC account.
                long held = agents ? scalarTx(AGENT_OWED_SQL) : waec ? 0L : heldInMainTx(agentsFree);
                long pending = scalarTx(agents ? AGENTS_PENDING_SQL : waec ? WAEC_PENDING_SQL : MAIN_PENDING_SQL);
                long free = monime - held - pending;
                if (minor + fee > free) {
                    throw new IllegalArgumentException("Not enough free money to withdraw " + money(minor) + " plus the service fee of "
                            + money(fee) + ". Available: " + money(Math.max(0, free))
                            + (agents ? " (the rest is owed to agents or already on its way out)." : waec ? " (the rest is already on its way out)." : " (the rest is held for admin wallets or already on its way out)."));
                }
            } else {
                // Same platform lock as the super admin path and transfers (always taken BEFORE a wallet row lock),
                // so several admins withdrawing at once cannot together promise more than the account really holds.
                lockPlatform();
                ensureWallet(me.getId());
                long balance = lockedBalance(me.getId());
                if (minor > balance) {
                    throw new IllegalArgumentException("Your wallet balance is " + money(balance) + ".");
                }
                long pendingNow = scalarTx(MAIN_PENDING_SQL);
                if (minor + fee > monime - pendingNow) {
                    throw new IllegalStateException("The payment account is busy or short right now. Please try again in a minute, or contact the super admin.");
                }
                long after = balance - minor;
                em.createNativeQuery("UPDATE admin_wallets SET balance_value = :b, updated_at = now() WHERE user_id = :u")
                        .setParameter("b", after).setParameter("u", me.getId()).executeUpdate();
                insertEntry(me.getId(), "WITHDRAWAL", minor, after, d.label(), null, null, id, me.getId());
            }
            Map<String, Object> w = new LinkedHashMap<>();
            w.put("id", id);
            w.put("owner_user_id", me.getId());
            w.put("scope", isSuper ? "PLATFORM" : "ADMIN");
            w.put("account", agents ? "AGENTS" : waec ? "WAEC" : "MAIN");
            w.put("amount_value", minor);
            w.put("fee_value", fee);
            w.put("method", d.method);
            w.put("provider_id", d.providerId);
            w.put("destination", d.destination);
            w.put("holder_name", d.holder == null || d.holder.isBlank() ? null : (d.holder.length() > 150 ? d.holder.substring(0, 150) : d.holder));
            insertRow("wallet_withdrawals", w);
        });
        log.info("Wallet: withdrawal {} of {} started by {}", id, money(minor), me.getEmail());
        audit.record(me, "WALLET", "WALLET_WITHDRAW", "Withdrew " + money(minor) + (agents ? " from the agents account" : waec ? " from the WAEC pin account" : "") + " (" + d.label() + ")", null,
                d.holder == null || d.holder.isBlank() ? null : d.holder, "Ref " + refOf(id)
                + (fee > 0 ? ", service fee " + money(fee) : ", no fee"), null);
        notifyWithdrawal(id, "started");
        safety.alert("WALLET_WITHDRAWAL", "Wallet withdrawal", me.getFullName() + " started a withdrawal of " + money(minor) + (agents ? " from the agents account" : waec ? " from the WAEC pin account" : "") + " to " + d.label() + ".");
        if (saveAccount) {
            try {
                storeSaved(me, d);
            } catch (RuntimeException e) {
                log.warn("Wallet: could not save the withdrawal account: {}", e.toString());
            }
        }
        submit(id);
        return summary(me);
    }

    /**
     * An approved agent withdraws part of their wallet to a mobile money number. It is paid from the separate agents
     * account, never from the main one. Same safety as admin withdrawals: PIN, single and daily limits, the wallet is
     * debited and the PENDING row written in one transaction under the platform lock, then Monime is called with the
     * fixed key "wallet-wd-{id}"; a failed payout gives the money back.
     */
    public Map<String, Object> withdrawAgent(User me, String method, String providerId, String destination, BigDecimal amount, String pin) {
        if (me == null || !"AGENT".equals(me.getRole())) throw new IllegalArgumentException("Only agents can withdraw here.");
        requireApprovedAgent(me.getId());
        safety.requireOpenForAdmins();
        User fresh = users.findById(me.getId()).orElseThrow(() -> new IllegalArgumentException("Agent account not found."));
        if (fresh.getPinHash() == null || fresh.getPinHash().isEmpty()) throw new IllegalArgumentException("Create your PIN first.");
        verifyPin(me, pin);
        long minor = toMinor(amount);
        requireWithinSingleLimit(me, minor);
        if (!monimeApi.agentConfigured()) throw new IllegalStateException("Withdrawals are not available yet. Please try again later.");
        final Dest d = resolveDestination(me, method, providerId, destination);
        final long monime = monimeApi.agentAvailableBalance(true);
        final UUID id = UUID.randomUUID();
        final long fee = feeOf(minor);   // paid by the agent: Monime's payout charge comes out of the agents account, never out of the main account

        tx.executeWithoutResult(st -> {
            lockPlatform();
            long usedToday = ((Number) em.createNativeQuery(
                    "SELECT COALESCE(SUM(amount_value), 0) FROM wallet_withdrawals WHERE owner_user_id = :u "
                            + "AND created_at > now() - interval '24 hours' AND status <> 'FAILED'")
                    .setParameter("u", me.getId()).getSingleResult()).longValue();
            if (usedToday + minor > safety.maxDailyMinor()) {
                safety.alertOnce("daily:" + me.getId(), "WALLET_LIMIT", "Withdrawal limit reached",
                        me.getFullName() + " (agent) tried to withdraw " + money(minor) + " and would go over the 24-hour limit of "
                                + money(safety.maxDailyMinor()) + ".");
                throw new IllegalArgumentException("This would go over the 24-hour withdrawal limit of " + money(safety.maxDailyMinor())
                        + " (already used " + money(usedToday) + "). Try again later.");
            }
            ensureWallet(me.getId());
            long balance = lockedBalance(me.getId());
            if (minor + fee > balance) {
                throw new IllegalArgumentException("Your wallet balance is " + money(balance) + ". You need " + money(minor + fee) + " (the amount plus the " + feePercentText() + " fee).");
            }
            long pendingNow = scalarTx(AGENTS_PENDING_SQL);
            if (minor + fee > monime - pendingNow) {
                safety.alertOnce("agentfund", "AGENT_ACCOUNT_SHORT", "Agents account needs money",
                        "An agent tried to withdraw " + money(minor) + " but the agents account has only " + money(Math.max(0, monime - pendingNow))
                                + " free. Move money from the main account to the agents account (Wallet > Move money).");
                throw new IllegalStateException("Withdrawals are busy right now. Please try again in a little while.");
            }
            long after = balance - minor - fee;
            em.createNativeQuery("UPDATE admin_wallets SET balance_value = :b, updated_at = now() WHERE user_id = :u")
                    .setParameter("b", after).setParameter("u", me.getId()).executeUpdate();
            insertEntry(me.getId(), "WITHDRAWAL", minor + fee, after, d.label() + (fee > 0 ? " (fee " + money(fee) + ")" : ""), null, null, id, me.getId());
            Map<String, Object> w = new LinkedHashMap<>();
            w.put("id", id);
            w.put("owner_user_id", me.getId());
            w.put("scope", "AGENT");
            w.put("account", "AGENTS");
            w.put("amount_value", minor);
            w.put("fee_value", fee);
            w.put("method", d.method);
            w.put("provider_id", d.providerId);
            w.put("destination", d.destination);
            w.put("holder_name", d.holder == null || d.holder.isBlank() ? null : (d.holder.length() > 150 ? d.holder.substring(0, 150) : d.holder));
            insertRow("wallet_withdrawals", w);
        });
        log.info("Wallet: agent withdrawal {} of {} started by {}", id, money(minor), me.getEmail());
        audit.record(me, "WALLET", "AGENT_WITHDRAW", "Agent withdrew " + money(minor) + " (" + d.label() + ")", null,
                d.holder == null || d.holder.isBlank() ? null : d.holder, "Ref " + refOf(id), null);
        notifyWithdrawal(id, "started");

        finishWithdrawalFast(id);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("reference", refOf(id));
        return out;
    }

    /**
     * Sends one PENDING withdrawal to Monime (idempotent) and records what Monime answered.
     * Safe to call again for the same id: the key "wallet-wd-{id}" makes Monime return the same payout.
     */
    void submit(UUID id) {
        Object[] row = loadWithdrawal(id);
        if (row == null) return;
        String status = (String) row[0];
        String existingPayout = (String) row[1];
        if (!"PENDING".equals(status) && !"REVIEW".equals(status)) return;
        if (existingPayout != null) return;
        if (safety.isFrozen()) return;   // frozen: stays PENDING and is sent after a super admin resumes
        long amount = ((Number) row[2]).longValue();
        String method = (String) row[3];
        String providerId = (String) row[4];
        String destination = (String) row[5];

        tx.executeWithoutResult(st -> em.createNativeQuery(
                "UPDATE wallet_withdrawals SET attempts = attempts + 1, updated_at = now() WHERE id = :id")
                .setParameter("id", id).executeUpdate());

        // A WAEC withdrawal is always paid from the WAEC account; it never falls back to the main one.
        final boolean fromWaec = "WAEC".equals(row[8]);
        final boolean fromAgents = "AGENTS".equals(row[8]);
        if ((fromWaec && !monimeApi.waecConfigured()) || (fromAgents && !monimeApi.agentConfigured())) {
            log.warn("Wallet: withdrawal {} is from the {} account but that account is not set up; it stays pending", id, row[8]);
            return;
        }
        final String sourceAccount = fromAgents ? monimeApi.agentAccountId() : fromWaec ? monimeApi.waecAccountId() : monimeProps.defaultFinancialAccountId();
        CreatePayoutRequest req = "bank".equals(method)
                ? CreatePayoutRequest.toBank(new Money(CURRENCY, amount), providerId, destination, sourceAccount)
                : CreatePayoutRequest.toMobileMoney(new Money(CURRENCY, amount), providerId, destination, sourceAccount);
        try {
            PayoutResult p = monimeClient.createPayout(req, "wallet-wd-" + id);
            if (p == null || p.id() == null || p.id().isBlank()) {
                log.warn("Wallet: Monime returned no payout id for withdrawal {}; will retry with the same key", id);
                return;
            }
            recordPayout(id, p.id());
            applyPayoutStatus(id, p);
        } catch (ResourceAccessException e) {
            log.warn("Wallet: withdrawal {} timed out; will retry with the same key", id);
        } catch (RestClientResponseException e) {
            int s = e.getStatusCode().value();
            if (s == 429 || s == 408 || s == 409 || s >= 500) {
                log.warn("Wallet: withdrawal {} got HTTP {} from Monime; will retry with the same key", id, s);
                return;
            }
            String body = e.getResponseBodyAsString();
            if (body != null && body.length() > 200) body = body.substring(0, 200);
            log.error("Wallet: Monime rejected withdrawal {} (HTTP {}): {}", id, s, body);
            failAndReverse(id, "The payment provider rejected this withdrawal (HTTP " + s + ").");
        }
    }

    /** Checks Monime for the real outcome of one open withdrawal. Called by WalletReconcileJob. */
    void reconcile(UUID id) {
        Object[] row = loadWithdrawal(id);
        if (row == null) return;
        String status = (String) row[0];
        String payoutId = (String) row[1];
        if (!"PENDING".equals(status) && !"REVIEW".equals(status)) return;
        if (payoutId == null) {
            int attempts = ((Number) row[6]).intValue();
            Instant created = instant(row[7]);
            if (created != null && created.plusSeconds(45).isAfter(Instant.now())) return;
            if (attempts >= 12) {
                tx.executeWithoutResult(st -> em.createNativeQuery(
                        "UPDATE wallet_withdrawals SET status = 'REVIEW', failure_reason = :r, updated_at = now() "
                                + "WHERE id = :id AND status = 'PENDING'")
                        .setParameter("r", "The payment service did not confirm this withdrawal after several tries. Please contact support before trying again.")
                        .setParameter("id", id).executeUpdate());
                return;
            }
            submit(id);
            return;
        }
        try {
            PayoutResult p = monimeClient.getPayout(payoutId);
            if (p != null) applyPayoutStatus(id, p);
        } catch (RuntimeException e) {
            log.warn("Wallet: could not read payout {} for withdrawal {}: {}", payoutId, id, e.toString());
        }
    }

    @SuppressWarnings("unchecked")
    List<UUID> openWithdrawalIds() {
        List<Object> rows = em.createNativeQuery(
                "SELECT id FROM wallet_withdrawals WHERE status IN ('PENDING', 'REVIEW') ORDER BY created_at LIMIT 50").getResultList();
        List<UUID> out = new ArrayList<>();
        for (Object r : rows) out.add((UUID) r);
        return out;
    }

    private void applyPayoutStatus(UUID id, PayoutResult p) {
        String s = p.status() == null ? "" : p.status();
        if ("completed".equalsIgnoreCase(s)) {
            Integer changed = tx.execute(st -> em.createNativeQuery(
                    "UPDATE wallet_withdrawals SET status = 'COMPLETED', completed_at = now(), updated_at = now(), failure_reason = NULL "
                            + "WHERE id = :id AND status IN ('PENDING', 'REVIEW')").setParameter("id", id).executeUpdate());
            if (changed != null && changed > 0) notifyWithdrawal(id, "completed");
        } else if ("failed".equalsIgnoreCase(s) || "rejected".equalsIgnoreCase(s) || "canceled".equalsIgnoreCase(s)) {
            String reason = p.failureDetail() != null && p.failureDetail().message() != null
                    ? p.failureDetail().message() : "The payment provider could not complete this withdrawal.";
            failAndReverse(id, reason.length() > 450 ? reason.substring(0, 450) : reason);
        }
    }

    private void recordPayout(UUID id, String payoutId) {
        tx.executeWithoutResult(st -> em.createNativeQuery(
                "UPDATE wallet_withdrawals SET monime_payout_id = :p, updated_at = now() WHERE id = :id AND monime_payout_id IS NULL")
                .setParameter("p", payoutId).setParameter("id", id).executeUpdate());
    }

    /** Marks a withdrawal FAILED and gives an admin's money back. Safe to run twice. */
    private void failAndReverse(UUID id, String reason) {
        final AtomicBoolean changed = new AtomicBoolean(false);
        tx.executeWithoutResult(st -> {
            @SuppressWarnings("unchecked")
            List<Object[]> rows = em.createNativeQuery(
                            "SELECT status, scope, owner_user_id, amount_value, fee_value FROM wallet_withdrawals WHERE id = :id FOR UPDATE")
                    .setParameter("id", id).getResultList();
            if (rows.isEmpty()) return;
            Object[] r = rows.get(0);
            String status = (String) r[0];
            if (!"PENDING".equals(status) && !"REVIEW".equals(status)) return;
            em.createNativeQuery("UPDATE wallet_withdrawals SET status = 'FAILED', failure_reason = :r, updated_at = now() WHERE id = :id")
                    .setParameter("r", reason).setParameter("id", id).executeUpdate();
            changed.set(true);
            if ("ADMIN".equals(r[1]) || "AGENT".equals(r[1])) {
                UUID owner = (UUID) r[2];
                long amount = ((Number) r[3]).longValue() + ("AGENT".equals(r[1]) && r[4] != null ? ((Number) r[4]).longValue() : 0L);
                ensureWallet(owner);
                lockedBalance(owner);
                long after = credit(owner, amount);
                insertEntry(owner, "WITHDRAWAL_REVERSAL", amount, after, "Withdrawal failed - money returned", null, null, id, null);
            }
        });
        if (changed.get()) notifyWithdrawal(id, "failed");
    }

    /** Emails the owner of a withdrawal (admin or super admin) at their registered address. Never throws. */
    @SuppressWarnings("unchecked")
    private void notifyWithdrawal(UUID id, String stage) {
        try {
            List<Object[]> rows = em.createNativeQuery(
                            "SELECT w.owner_user_id, w.amount_value, w.fee_value, w.method, w.provider_id, w.destination, "
                                    + "w.holder_name, w.failure_reason, w.scope FROM wallet_withdrawals w WHERE w.id = :id")
                    .setParameter("id", id).getResultList();
            if (rows.isEmpty()) return;
            Object[] r = rows.get(0);
            User owner = users.findById((UUID) r[0]).orElse(null);
            if (owner == null) return;
            String dest = ("momo".equals(r[3]) ? MOMO_PROVIDERS.getOrDefault((String) r[4], "Mobile money") : "Bank")
                    + " " + r[5] + (r[6] == null ? "" : " (" + r[6] + ")");
            String ttl = "completed".equals(stage) ? "Withdrawal completed" : ("failed".equals(stage) ? "Withdrawal failed" : "Withdrawal requested");
            inAppNotice(owner.getId(), ttl, "Your withdrawal of " + money(((Number) r[1]).longValue()) + " to " + dest + (r[7] != null && "failed".equals(stage) ? ". " + r[7] : "."),
                    new String[][] {{"Reference", refOf(id)}});
            if ("started".equals(stage)) return;   // the request is an in-app notice only; the email comes when it is completed or fails
            emails.sendWalletWithdrawalEmail(owner, stage, money(((Number) r[1]).longValue()),
                    ((Number) r[2]).longValue() == 0 ? "Free" : money(((Number) r[2]).longValue()), dest, (String) r[7], refOf(id));
        } catch (RuntimeException e) {
            log.warn("Wallet: could not queue the withdrawal email for {}: {}", id, e.toString());
        }
    }

    private Object[] loadWithdrawal(UUID id) {
        @SuppressWarnings("unchecked")
        List<Object[]> rows = em.createNativeQuery(
                        "SELECT status, monime_payout_id, amount_value, method, provider_id, destination, attempts, created_at, account "
                                + "FROM wallet_withdrawals WHERE id = :id")
                .setParameter("id", id).getResultList();
        return rows.isEmpty() ? null : rows.get(0);
    }

    // Destination checks
    private record Dest(String method, String providerId, String destination, String holder, String providerName) {
        String label() {
            return ("momo".equals(method) ? MOMO_PROVIDERS.getOrDefault(providerId, "Mobile money") : "Bank") + " " + destination;
        }
    }

    private Dest resolveDestination(User me, String method, String providerId, String destination) {
        String m = method == null ? "" : method.trim().toLowerCase();
        String p = providerId == null ? "" : providerId.trim();
        String d = destination == null ? "" : destination.trim();
        if ("momo".equals(m)) {
            if (!MOMO_PROVIDERS.containsKey(p)) throw new IllegalArgumentException("Choose Orange Money or Africell.");
            if (!d.matches("^\\+232\\d{8}$")) throw new IllegalArgumentException("Phone number must look like +23277123456.");
            String holder = null;
            try {
                ProviderKycResult kyc = monimeClient.getProviderKyc(p, d);
                if (kyc != null && kyc.account() != null) {
                    holder = kyc.account().holderName() != null ? kyc.account().holderName() : kyc.account().name();
                }
            } catch (RuntimeException e) {
                log.warn("Wallet: name lookup failed for {} {}: {}", p, d, e.toString());
            }
            return new Dest("momo", p, d, holder, MOMO_PROVIDERS.get(p));
        }
        if ("bank".equals(m)) {
            if (p.isEmpty()) throw new IllegalArgumentException("Choose a bank.");
            String account = BankTransferService.normalizeAccountNumber(d);
            if (account == null || account.isBlank()) throw new IllegalArgumentException("Enter the bank account number.");
            BankAccountVerificationResponse v = banks.verifyAccount(me.getId(), p, account);
            if (v == null || !v.verified()) {
                throw new IllegalArgumentException(v != null && v.message() != null ? v.message() : "The bank account could not be verified.");
            }
            return new Dest("bank", p, account, v.holderName(), v.bankName());
        }
        throw new IllegalArgumentException("Choose mobile money or bank.");
    }

    // PIN, roles, money helpers
    /** USSD: the PIN can only be tried while it is not disabled (two wrong tries disable it until the admin logs in again). */
    public void verifyPinForUssd(User me, String pin) {
        assertPinUsableForUssd(me);
        verifyPin(me, pin);
    }

    public void assertPinUsableForUssd(User me) {
        User fresh = users.findById(me.getId()).orElseThrow(() -> new IllegalArgumentException("Admin account not found."));
        if (fresh.getPinAttempts() >= 2) {
            throw new IllegalStateException("PIN is disabled. Open the Admin app and log in again to use it.");
        }
    }

    public void verifyPin(User me, String pin) {
        if (pin == null || !pin.matches("^\\d{4}$")) throw new IllegalArgumentException("Enter your 4-digit PIN.");
        User fresh = users.findById(me.getId()).orElseThrow(() -> new IllegalArgumentException("Admin account not found."));
        if (fresh.getPinHash() == null || fresh.getPinHash().isEmpty()) {
            throw new IllegalArgumentException("Set your admin PIN first (Menu > Change PIN).");
        }
        if (passwordEncoder.matches(pin, fresh.getPinHash())) {
            users.clearFailedPinAttempts(me.getId());
            return;
        }
        com.glr.deenwallet.monitoring.SecurityTag.tag("PIN_FAILED");
        users.recordFailedPinAttempt(me.getId(), Instant.now());
        audit.record(me, "SECURITY", "WRONG_PIN", "Entered a wrong PIN in Wallet", null, null, null, null);
        User state = users.findById(me.getId()).orElse(fresh);
        if (state.getPinAttempts() >= 2) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "PIN is disabled. Please log in again.");
        }
        throw new IllegalArgumentException("Wrong PIN. Please try again.");
    }

    static boolean isSuper(User u) {
        return u != null && "SUPER_ADMIN".equals(u.getRole());
    }

    private void requireSuper(User u) {
        if (!isSuper(u)) throw new IllegalArgumentException("Only a super admin can do this.");
    }

    /** One withdrawal / transfer may not exceed the single-amount limit set on the server. */
    private void requireWithinSingleLimit(User me, long minor) {
        long max = safety.maxSingleMinor();
        if (minor > max) {
            safety.alertOnce("single:" + me.getId(), "WALLET_LIMIT", "Withdrawal limit reached",
                    me.getFullName() + " tried to move " + money(minor) + ", above the single limit of " + money(max) + ".");
            throw new IllegalArgumentException("That is above the single limit of " + money(max)
                    + ". Use a smaller amount, or ask the server owner to raise the limit.");
        }
    }

    static long toMinor(BigDecimal amount) {
        if (amount == null) throw new IllegalArgumentException("Enter an amount.");
        BigDecimal scaled;
        try {
            scaled = amount.setScale(2, RoundingMode.UNNECESSARY);
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException("The amount can have at most 2 decimal places.");
        }
        long minor = scaled.movePointRight(2).longValueExact();
        if (minor < MIN_MINOR) throw new IllegalArgumentException("The minimum amount is " + money(MIN_MINOR) + ".");
        if (minor > MAX_MINOR) throw new IllegalArgumentException("That amount is too large.");
        return minor;
    }

    static String money(long minor) {
        return CURRENCY + " " + BigDecimal.valueOf(minor).movePointLeft(2).setScale(2, RoundingMode.UNNECESSARY).toPlainString();
    }

    // Small SQL helpers
    private void lockPlatform() {
        // CAST: the function returns "void", which Hibernate cannot read as a result column.
        em.createNativeQuery("SELECT CAST(pg_advisory_xact_lock(:k) AS text)").setParameter("k", ADVISORY_LOCK).getSingleResult();
    }

    private void ensureWallet(UUID userId) {
        em.createNativeQuery("INSERT INTO admin_wallets (user_id, balance_value) VALUES (:u, 0) ON CONFLICT (user_id) DO NOTHING")
                .setParameter("u", userId).executeUpdate();
    }

    private long lockedBalance(UUID userId) {
        return ((Number) em.createNativeQuery("SELECT balance_value FROM admin_wallets WHERE user_id = :u FOR UPDATE")
                .setParameter("u", userId).getSingleResult()).longValue();
    }

    /** Adds money to an admin wallet (creating it if needed) and returns the new balance. Must run in a transaction. */
    long credit(UUID userId, long minor) {
        ensureWallet(userId);
        long balance = lockedBalance(userId);
        long after = balance + minor;
        em.createNativeQuery("UPDATE admin_wallets SET balance_value = :b, updated_at = now() WHERE user_id = :u")
                .setParameter("b", after).setParameter("u", userId).executeUpdate();
        return after;
    }

    void insertEntry(UUID userId, String kind, long amount, long balanceAfter, String note,
                             UUID counterpartyId, String counterpartyName, UUID withdrawalId, UUID createdBy) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("id", UUID.randomUUID());
        e.put("user_id", userId);
        e.put("kind", kind);
        e.put("amount_value", amount);
        e.put("balance_after", balanceAfter);
        e.put("note", note);
        e.put("counterparty_id", counterpartyId);
        e.put("counterparty_name", counterpartyName);
        e.put("withdrawal_id", withdrawalId);
        e.put("created_by", createdBy);
        insertRow("wallet_entries", e);
    }

    /**
     * INSERT of only the non-null columns. (A null bound without a type is sent to PostgreSQL as "bytea" by
     * Hibernate, which fails for uuid / text columns; leaving the column out gives the same row.)
     * Column names are fixed strings from this class, never user input.
     */
    private void insertRow(String table, Map<String, Object> columns) {
        StringBuilder names = new StringBuilder();
        StringBuilder marks = new StringBuilder();
        List<Object> values = new ArrayList<>();
        for (Map.Entry<String, Object> c : columns.entrySet()) {
            if (c.getValue() == null) continue;
            if (names.length() > 0) { names.append(", "); marks.append(", "); }
            names.append(c.getKey());
            marks.append(":p").append(values.size());
            values.add(c.getValue());
        }
        var q = em.createNativeQuery("INSERT INTO " + table + " (" + names + ") VALUES (" + marks + ")");
        for (int i = 0; i < values.size(); i++) q.setParameter("p" + i, values.get(i));
        q.executeUpdate();
    }

    private long scalar(String sql, Object... params) {
        var q = em.createNativeQuery(sql);
        if (params.length > 0) q.setParameter("u", params[0]);
        return ((Number) q.getSingleResult()).longValue();
    }

    private long scalarTx(String sql) {
        return ((Number) em.createNativeQuery(sql).getSingleResult()).longValue();
    }

    private static Instant instant(Object o) {
        if (o instanceof Instant i) return i;
        if (o instanceof Timestamp t) return t.toInstant();
        if (o instanceof java.time.OffsetDateTime odt) return odt.toInstant();
        if (o instanceof java.time.ZonedDateTime zdt) return zdt.toInstant();
        if (o instanceof java.util.Date dt) return dt.toInstant();
        return null;
    }
}
