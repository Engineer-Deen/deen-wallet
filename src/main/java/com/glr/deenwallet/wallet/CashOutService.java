package com.glr.deenwallet.wallet;

import com.glr.deenwallet.audit.AuditService;
import com.glr.deenwallet.notification.NotificationService;
import com.glr.deenwallet.notification.PushNotificationService;
import com.glr.deenwallet.safety.MoneySafetyService;
import com.glr.deenwallet.settings.PlatformSettings;
import com.glr.deenwallet.user.User;
import com.glr.deenwallet.user.UserRepository;
import com.glr.deenwallet.userwallet.UserWallet;
import com.glr.deenwallet.userwallet.UserWalletRepository;
import com.glr.deenwallet.userwallet.UserWalletService;
import com.glr.deenwallet.userwallet.WalletSweepService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * DeenWallet Cash Out: a customer asks for cash, a DeenWallet agent (an admin) pays it in person.
 *
 * How the money stays safe:
 *  - Asking takes the amount (and the fee) out of the customer's balance in the SAME database transaction that writes the request,
 *    so the money is held and cannot be spent twice. The customer gets a 6-digit code.
 *  - The agent types the code in the Admin app, sees the customer's name and the cash to pay, and confirms with the admin PIN.
 *    One guarded UPDATE (OPEN to PAID) decides who wins, so a code can never be paid twice. In the same transaction the agent's admin
 *    wallet is credited with the amount, and the held money (amount + fee) is queued to move from the customers' provider account to the
 *    MAIN account (the fee stays with DeenWallet).
 *  - A request that is cancelled or not collected within 24 hours gives the held money back, once (the give-back row has a unique reference).
 */
@Service
public class CashOutService {

    private static final Logger log = LoggerFactory.getLogger(CashOutService.class);
    private static final SecureRandom RANDOM = new SecureRandom();

    public record Open(UUID id, String code, long amountMinor, long feeMinor, long totalMinor, Instant expiresAt) { }

    public record Config(boolean enabled, BigDecimal feePercent, long minMinor, long maxMinor, long balanceMinor, Open open) { }

    public record Lookup(String customerName, String customerPhone, long amountMinor, Instant expiresAt) { }

    public record Paid(String customerName, long amountMinor, long commissionMinor) { }

    public record AgentLookup(String agentName, String shopName, String agentCode, long amountMinor, long feeMinor, long totalMinor) { }

    public record AgentPaid(String agentName, String shopName, long amountMinor, long feeMinor, long totalMinor, long balanceMinor, String transactionId) { }

    private record AgentRef(UUID id, String name, String shop, String code) { }

    @PersistenceContext
    private EntityManager em;

    private final TransactionTemplate tx;
    private final UserRepository users;
    private final UserWalletService customerWallet;
    private final UserWalletRepository balances;
    private final WalletSweepService sweeps;
    private final WalletService wallet;
    private final MoneySafetyService safety;
    private final AuditService audit;
    private final NotificationService notifications;
    private final PushNotificationService push;

    public CashOutService(TransactionTemplate tx, UserRepository users, UserWalletService customerWallet, UserWalletRepository balances,
                          WalletSweepService sweeps, WalletService wallet, MoneySafetyService safety, AuditService audit,
                          NotificationService notifications, PushNotificationService push) {
        this.tx = tx;
        this.users = users;
        this.customerWallet = customerWallet;
        this.balances = balances;
        this.sweeps = sweeps;
        this.wallet = wallet;
        this.safety = safety;
        this.audit = audit;
        this.notifications = notifications;
        this.push = push;
    }

    // Money helpers
    /**
     * DeenWallet's share of the agent's fee on a cash out: a percent of the cash amount (Fees and Limits), only from the set cash amount upwards,
     * and never more than the fee itself. Below that amount the agent keeps all of the fee.
     */
    static long dwShare(long amountMinor, long feeMinor) {
        if (feeMinor <= 0 || amountMinor < PlatformSettings.minor(PlatformSettings.CASHOUT_DW_FROM)) return 0L;
        long share = feeOf(amountMinor, PlatformSettings.fraction(PlatformSettings.CASHOUT_DW_PCT));
        return Math.max(0L, Math.min(share, feeMinor));
    }

    /** The fee on an amount, in minor units, rounded to the nearest unit. */
    public static long feeOf(long amountMinor, BigDecimal fraction) {
        return BigDecimal.valueOf(amountMinor).multiply(fraction).setScale(0, RoundingMode.HALF_UP).longValueExact();
    }

    private static long toMinor(BigDecimal amount) {
        if (amount == null) throw new IllegalArgumentException("Enter the amount.");
        BigDecimal scaled;
        try {
            scaled = amount.setScale(2, RoundingMode.UNNECESSARY);
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException("The amount can have at most 2 decimal places.");
        }
        return scaled.movePointRight(2).longValueExact();
    }

    private static String money(long minor) {
        return "SLE " + BigDecimal.valueOf(minor, 2).toPlainString();
    }

    private static UUID uuid(Object o) {
        return o instanceof UUID u ? u : UUID.fromString(String.valueOf(o));
    }

    private static Instant instant(Object o) {
        if (o instanceof Timestamp t) return t.toInstant();
        if (o instanceof java.time.OffsetDateTime d) return d.toInstant();
        if (o instanceof Instant i) return i;
        return null;
    }

    // Customer side
    private User requireCustomer(UUID userId) {
        safety.requireOpenForCustomers();
        if (!customerWallet.canSpend()) throw new IllegalStateException("Cash out is not available right now.");
        User u = users.findById(userId).orElseThrow(() -> new IllegalArgumentException("User not found"));
        if (!"USER".equals(u.getRole())) throw new IllegalArgumentException("Cash out is for customers.");
        if (!u.isActive()) throw new IllegalStateException("Account is inactive. Please contact support.");
        if (u.isLocked()) throw new IllegalStateException("Account is locked. Please contact support.");
        if (!u.isEmailVerified()) throw new IllegalStateException("Please verify your email first.");
        return u;
    }

    @SuppressWarnings("unchecked")
    private Open openOf(UUID userId) {
        List<Object[]> rows = em.createNativeQuery("SELECT id, code, amount_minor, fee_minor, expires_at FROM wallet_cashouts "
                        + "WHERE customer_id = :c AND status = 'OPEN' AND expires_at > now() LIMIT 1")
                .setParameter("c", userId).getResultList();
        if (rows.isEmpty()) return null;
        Object[] r = rows.get(0);
        long a = ((Number) r[2]).longValue(), f = ((Number) r[3]).longValue();
        return new Open(uuid(r[0]), String.valueOf(r[1]), a, f, a + f, instant(r[4]));
    }

    /** What the Cash Out screen needs: the limits, the fee, the balance and the customer's open request, if any. */
    public Config config(UUID userId) {
        long bal = balances.findById(userId).map(UserWallet::getBalanceMinor).orElse(0L);
        return new Config(customerWallet.canSpend(), PlatformSettings.get(PlatformSettings.CASHOUT_FEE), PlatformSettings.minor(PlatformSettings.CASHOUT_MIN),
                PlatformSettings.minor(PlatformSettings.CASHOUT_MAX), bal, openOf(userId));
    }

    /**
     * Asks for cash. The amount and the fee leave the balance now and are held. requestId makes a double tap return the first request.
     * One open request per customer at a time.
     */
    public Open request(UUID userId, BigDecimal amount, String requestId) {
        requireCustomer(userId);
        final long minor = toMinor(amount);
        final long min = PlatformSettings.minor(PlatformSettings.CASHOUT_MIN), max = PlatformSettings.minor(PlatformSettings.CASHOUT_MAX);
        if (minor < min) throw new IllegalArgumentException("The smallest cash out is " + money(min) + ".");
        if (minor > max) throw new IllegalArgumentException("The largest cash out is " + money(max) + ".");
        final String rid = requestId == null ? "" : requestId.trim();
        if (!rid.matches("[A-Za-z0-9-]{8,64}")) throw new IllegalArgumentException("Please close this window and try again.");
        final long fee = feeOf(minor, PlatformSettings.fraction(PlatformSettings.CASHOUT_FEE));
        final UUID id = UUID.randomUUID();
        try {
            Open made = tx.execute(st -> {
                @SuppressWarnings("unchecked")
                List<Object> same = em.createNativeQuery("SELECT CAST(id AS text) FROM wallet_cashouts WHERE customer_id = :c AND request_id = :r")
                        .setParameter("c", userId).setParameter("r", rid).getResultList();
                if (!same.isEmpty()) return openOf(userId);       // the same tap again: show the first result
                if (openOf(userId) != null) throw new IllegalArgumentException("You already have an open cash out. Collect it or cancel it first.");
                String code = newCode();
                em.createNativeQuery("INSERT INTO wallet_cashouts (id, customer_id, amount_minor, fee_minor, code, request_id, expires_at) "
                                + "VALUES (:id, :c, :a, :f, :code, :r, now() + interval '24 hours')")
                        .setParameter("id", id).setParameter("c", userId).setParameter("a", minor).setParameter("f", fee)
                        .setParameter("code", code).setParameter("r", rid).executeUpdate();
                if (!customerWallet.debitForTransaction(userId, id, minor + fee, fee, "Cash out at a DeenWallet agent - held until you collect")) {
                    throw new IllegalArgumentException("Your balance is too low for this.");   // rolls the request back too
                }
                return openOf(userId);
            });
            if (made == null) throw new IllegalStateException("Could not start the cash out. Please try again.");
            log.info("Cash out {} requested by {}: {} minor units (+{} fee)", made.id(), userId, minor, fee);
            return made;
        } catch (DataIntegrityViolationException e) {
            throw new IllegalStateException("Could not start the cash out. Please try again.");
        }
    }

    /** A 6-digit code that no other OPEN request uses (a taken one is simply drawn again). Runs inside the request transaction. */
    private String newCode() {
        for (int i = 0; i < 20; i++) {
            String code = String.format("%06d", RANDOM.nextInt(1_000_000));
            Number n = (Number) em.createNativeQuery("SELECT COUNT(*) FROM wallet_cashouts WHERE code = :c AND status = 'OPEN'")
                    .setParameter("c", code).getSingleResult();
            if (n.longValue() == 0) return code;
        }
        throw new IllegalStateException("Could not start the cash out. Please try again.");
    }

    /** The customer cancels an open request: the held money comes back, once. */
    public void cancel(UUID userId, UUID id) {
        requireCustomer(userId);
        Boolean done = tx.execute(st -> close(id, userId, "CANCELLED", "Cash out cancelled - money returned"));
        if (!Boolean.TRUE.equals(done)) throw new IllegalArgumentException("This cash out is no longer open.");
    }

    /** Closes an OPEN request (CANCELLED or EXPIRED) and returns the held money. Must run inside a transaction. owner may be null (the clock). */
    private boolean close(UUID id, UUID owner, String status, String note) {
        @SuppressWarnings("unchecked")
        List<Object[]> rows = owner == null
                ? em.createNativeQuery("SELECT customer_id, amount_minor, fee_minor FROM wallet_cashouts WHERE id = :id AND status = 'OPEN' FOR UPDATE")
                        .setParameter("id", id).getResultList()
                : em.createNativeQuery("SELECT customer_id, amount_minor, fee_minor FROM wallet_cashouts WHERE id = :id AND status = 'OPEN' AND customer_id = :o FOR UPDATE")
                        .setParameter("id", id).setParameter("o", owner).getResultList();
        if (rows.isEmpty()) return false;
        Object[] r = rows.get(0);
        int changed = em.createNativeQuery("UPDATE wallet_cashouts SET status = :s, closed_at = now() WHERE id = :id AND status = 'OPEN'")
                .setParameter("s", status).setParameter("id", id).executeUpdate();
        if (changed != 1) return false;
        UUID customer = uuid(r[0]);
        long total = ((Number) r[1]).longValue() + ((Number) r[2]).longValue();
        customerWallet.refundForTransaction(customer, id, total, note);
        return true;
    }

    /** Gives back every request that was not collected in time. Runs every 5 minutes; safe to run on several servers at once. */
    @Scheduled(fixedDelay = 300_000, initialDelay = 90_000)
    public void expireOld() {
        try {
            @SuppressWarnings("unchecked")
            List<Object> ids = em.createNativeQuery("SELECT CAST(id AS text) FROM wallet_cashouts WHERE status = 'OPEN' AND expires_at <= now() ORDER BY expires_at LIMIT 100")
                    .getResultList();
            for (Object o : ids) {
                UUID id = UUID.fromString(String.valueOf(o));
                try {
                    Boolean done = tx.execute(st -> close(id, null, "EXPIRED", "Cash out not collected in time - money returned"));
                    if (Boolean.TRUE.equals(done)) log.info("Cash out {} expired and the money was returned", id);
                } catch (RuntimeException e) {
                    log.warn("Cash out {} could not be closed: {}", id, e.toString());
                }
            }
        } catch (RuntimeException e) {
            log.warn("Cash out expiry check failed: {}", e.toString());
        }
    }

    // Customer pays an agent with the agent's code: instant, no waiting code
    @SuppressWarnings("unchecked")
    private AgentRef findAgent(UUID customerId, String code) {
        String c = code == null ? "" : code.replaceAll("\\s", "").toUpperCase(java.util.Locale.ROOT);
        if (!c.matches("[A-Z0-9]{6}")) throw new IllegalArgumentException("Enter the agent's 6-character code.");
        List<Object> rows = em.createNativeQuery("SELECT CAST(user_id AS text) FROM agent_profiles WHERE upper(agent_code) = :c AND status = 'APPROVED' LIMIT 1")
                .setParameter("c", c).getResultList();
        String notFound = "We could not find an active agent with this code. Check the code and try again.";
        if (rows.isEmpty()) throw new IllegalArgumentException(notFound);
        User agent = users.findById(UUID.fromString(String.valueOf(rows.get(0)))).orElseThrow(() -> new IllegalArgumentException(notFound));
        if (!"AGENT".equals(agent.getRole()) || !agent.isActive() || agent.isLocked()) throw new IllegalArgumentException(notFound);
        if (agent.getId().equals(customerId)) throw new IllegalArgumentException("You cannot cash out to your own agent account.");
        List<Object> shop = em.createNativeQuery("SELECT shop_name FROM agent_profiles WHERE user_id = :u").setParameter("u", agent.getId()).getResultList();
        String name = agent.getFullName() == null || agent.getFullName().isBlank() ? "DeenWallet agent" : agent.getFullName().trim().replaceAll("\\s+", " ");
        return new AgentRef(agent.getId(), name, shop.isEmpty() || shop.get(0) == null ? "" : String.valueOf(shop.get(0)), c);
    }

    private long[] agentQuote(UUID customerId, BigDecimal amount) {
        final long minor = toMinor(amount);
        final long min = PlatformSettings.minor(PlatformSettings.CASHOUT_MIN), max = PlatformSettings.minor(PlatformSettings.CASHOUT_MAX);
        if (minor < min) throw new IllegalArgumentException("The smallest cash out is " + money(min) + ".");
        if (minor > max) throw new IllegalArgumentException("The largest cash out is " + money(max) + ".");
        long fee = feeOf(minor, PlatformSettings.fraction(PlatformSettings.CASHOUT_FEE));
        return new long[] {minor, fee, minor + fee};
    }

    /** Step 1: finds the agent by code and shows the name, the business, the fee and the total. Nothing is taken. */
    public AgentLookup lookupAgentCode(UUID customerId, String code, BigDecimal amount) {
        requireCustomer(customerId);
        AgentRef a = findAgent(customerId, code);
        long[] q = agentQuote(customerId, amount);
        long bal = balances.findById(customerId).map(UserWallet::getBalanceMinor).orElse(0L);
        if (q[2] > bal) throw new IllegalArgumentException("Your balance is too low for this.");
        return new AgentLookup(a.name(), a.shop(), a.code(), q[0], q[1], q[2]);
    }

    /**
     * Step 2: the customer confirmed with the PIN. In ONE database transaction the amount and the fee leave the customer's balance, a PAID cash out
     * is written (so Admin > Cash Out and the reports include it) and the agent's wallet is credited with the amount plus the fee as commission.
     * requestId makes a double tap return the first result instead of paying twice.
     */
    @SuppressWarnings("unchecked")
    public AgentPaid payAgentCode(UUID customerId, String code, BigDecimal amount, String requestId) {
        final User cust = requireCustomer(customerId);
        final AgentRef agent = findAgent(customerId, code);
        final long[] q = agentQuote(customerId, amount);
        final String rid = requestId == null ? "" : requestId.trim();
        if (!rid.matches("[A-Za-z0-9-]{8,64}")) throw new IllegalArgumentException("Please close this window and try again.");
        final UUID id = UUID.randomUUID();
        final UUID[] done = new UUID[] {id};
        try {
            tx.executeWithoutResult(st -> {
                List<Object> same = em.createNativeQuery("SELECT CAST(id AS text) FROM wallet_cashouts WHERE customer_id = :c AND request_id = :r")
                        .setParameter("c", customerId).setParameter("r", rid).getResultList();
                if (!same.isEmpty()) { done[0] = null; return; }     // the same tap again: nothing more to do
                em.createNativeQuery("INSERT INTO wallet_cashouts (id, customer_id, amount_minor, fee_minor, code, status, request_id, agent_id, expires_at, paid_at, closed_at) "
                                + "VALUES (:id, :c, :a, :f, :code, 'PAID', :r, :ag, now(), now(), now())")
                        .setParameter("id", id).setParameter("c", customerId).setParameter("a", q[0]).setParameter("f", q[1])
                        .setParameter("code", agent.code()).setParameter("r", rid).setParameter("ag", agent.id()).executeUpdate();
                if (!customerWallet.debitForTransaction(customerId, id, q[2], q[1], "Cash out at " + (agent.shop().isBlank() ? agent.name() : agent.shop()) + " (agent code)")) {
                    throw new IllegalArgumentException("Your balance is too low for this.");   // rolls the cash out row back too
                }
                long after = wallet.credit(agent.id(), q[0]);
                wallet.insertEntry(agent.id(), "CASHOUT_PAID", q[0], after, "Paid cash to " + cust.getFullName() + " (cash out by agent code)",
                        cust.getId(), cust.getFullName(), null, agent.id());
                final long agentFee = q[1] - dwShare(q[0], q[1]);   // the agent keeps the fee, minus DeenWallet's share on large cash outs
                if (agentFee > 0) {
                    long afterCommission = wallet.credit(agent.id(), agentFee);
                    wallet.insertEntry(agent.id(), "CASHOUT_COMMISSION", agentFee, afterCommission, "Commission on a cash out of " + money(q[0]),
                            cust.getId(), cust.getFullName(), null, agent.id());
                }
                sweeps.accrue("co-" + id, WalletSweepService.MAIN, q[0] + q[1], "Cash out " + id);
            });
        } catch (DataIntegrityViolationException e) {
            throw new IllegalStateException("Could not complete the cash out. Please try again.");
        }
        long balance = balances.findById(customerId).map(UserWallet::getBalanceMinor).orElse(0L);
        if (done[0] == null) {
            // A repeat of a request that already went through: report it again without touching any money.
            List<Object[]> rows = em.createNativeQuery("SELECT CAST(id AS text), amount_minor, fee_minor FROM wallet_cashouts WHERE customer_id = :c AND request_id = :r")
                    .setParameter("c", customerId).setParameter("r", rid).getResultList();
            Object[] r = rows.get(0);
            long a = ((Number) r[1]).longValue(), f = ((Number) r[2]).longValue();
            return new AgentPaid(agent.name(), agent.shop(), a, f, a + f, balance, UserWalletService.cleanId("ws-" + r[0], UUID.fromString(String.valueOf(r[0])), Instant.now()));
        }
        log.info("Cash out {} by agent code: customer {} paid agent {} {} minor units (+{} fee)", id, customerId, agent.id(), q[0], q[1]);
        audit.record(cust, "WALLET", "CASHOUT_AGENT_CODE", "Cash out of " + money(q[0]) + " with agent code " + agent.code(), agent.id(), agent.name(), null, null);
        wallet.agentNotice(agent.id(), "Cash out paid", "A customer paid you by your agent code. Give the customer the cash. The amount and your commission were added to your wallet.", new String[][] {
                {"Customer", cust.getFullName()}, {"Cash to give", money(q[0])}, {"Your commission", money(q[1])},
                {"Wallet balance", money(wallet.agentBalanceMinor(agent.id()))}});
        try {
            String msg = "You paid " + money(q[2]) + " to " + agent.name() + (agent.shop().isBlank() ? "" : " (" + agent.shop() + ")") + ". Collect " + money(q[0]) + " in cash from the agent.";
            notifications.create(customerId, "WALLET_SPEND", "DEBIT - Cash out at an agent", msg, null, null);
            push.sendToUser(customerId, "DEBIT - Cash out at an agent", msg, Map.of("type", "WALLET_SPEND"));
            String agentMsg = cust.getFullName() + " paid you " + money(q[0]) + " by your agent code. Give the customer the cash.";
            notifications.create(agent.id(), "WALLET_TOPUP", "CREDIT - Cash out paid", agentMsg, null, null);
            push.sendToUser(agent.id(), "CREDIT - Cash out paid", agentMsg, Map.of("type", "WALLET_TOPUP"));
        } catch (RuntimeException e) {
            log.warn("Could not send the cash out {} notices: {}", id, e.toString());
        }
        return new AgentPaid(agent.name(), agent.shop(), q[0], q[1], q[2], balance, UserWalletService.cleanId("ws-" + id, id, Instant.now()));
    }

    // Agent side (an admin)
    @SuppressWarnings("unchecked")
    private void requireAgent(User me) {
        if (me != null && "AGENT".equals(me.getRole())) {
            List<Object> st = em.createNativeQuery("SELECT status FROM agent_profiles WHERE user_id = :u").setParameter("u", me.getId()).getResultList();
            if (st.isEmpty() || !"APPROVED".equals(String.valueOf(st.get(0)))) throw new IllegalArgumentException("Your agent account is not approved.");
            return;
        }
        if (me == null || (!"ADMIN".equals(me.getRole()) && !"SUPER_ADMIN".equals(me.getRole()))) {
            throw new IllegalArgumentException("Only admins and agents can pay a cash out.");
        }
    }

    /** The agent's commission: a share of the cash amount (Fees and Limits), paid out of the fee and never more than the fee. */

    private static String cleanCode(String code) {
        String c = code == null ? "" : code.replaceAll("\\s", "");
        if (!c.matches("\\d{6}")) throw new IllegalArgumentException("Enter the customer's 6-digit code.");
        return c;
    }

    /** Shows the agent whose request this is and how much cash to hand over. */
    @SuppressWarnings("unchecked")
    public Lookup lookup(User me, String code) {
        requireAgent(me);
        String c = cleanCode(code);
        List<Object[]> rows = em.createNativeQuery("SELECT customer_id, amount_minor, expires_at FROM wallet_cashouts "
                        + "WHERE code = :c AND status = 'OPEN' AND expires_at > now() LIMIT 1").setParameter("c", c).getResultList();
        if (rows.isEmpty()) throw new IllegalArgumentException("This code is not valid, was already paid, or has expired.");
        Object[] r = rows.get(0);
        User cust = users.findById(uuid(r[0])).orElseThrow(() -> new IllegalArgumentException("This code is not valid."));
        String name = cust.getFullName() == null || cust.getFullName().isBlank() ? "DeenWallet customer" : cust.getFullName().trim().replaceAll("\\s+", " ");
        return new Lookup(name, WalletService.maskPhone(cust.getPhone()), ((Number) r[1]).longValue(), instant(r[2]));
    }

    /**
     * The agent confirms they paid the cash. The admin PIN is checked first. The request moves OPEN to PAID in one guarded statement, and in
     * the same transaction the agent's admin wallet is credited and the held money is queued to move to the MAIN account.
     */
    @SuppressWarnings("unchecked")
    public Paid pay(User me, String code, String pin) {
        requireAgent(me);
        safety.requireOpenForAdmins();
        String c = cleanCode(code);
        wallet.verifyPin(me, pin);
        final UUID[] custId = new UUID[1];
        final long[] amount = new long[1];
        final long[] commission = new long[1];
        final UUID[] cashId = new UUID[1];
        tx.executeWithoutResult(st -> {
            List<Object[]> rows = em.createNativeQuery("SELECT id, customer_id, amount_minor, fee_minor FROM wallet_cashouts "
                            + "WHERE code = :c AND status = 'OPEN' AND expires_at > now() FOR UPDATE").setParameter("c", c).getResultList();
            if (rows.isEmpty()) throw new IllegalArgumentException("This code is not valid, was already paid, or has expired.");
            Object[] r = rows.get(0);
            cashId[0] = uuid(r[0]);
            custId[0] = uuid(r[1]);
            amount[0] = ((Number) r[2]).longValue();
            long fee = ((Number) r[3]).longValue();
            int changed = em.createNativeQuery("UPDATE wallet_cashouts SET status = 'PAID', agent_id = :a, paid_at = now() WHERE id = :id AND status = 'OPEN'")
                    .setParameter("a", me.getId()).setParameter("id", cashId[0]).executeUpdate();
            if (changed != 1) throw new IllegalArgumentException("This code is not valid, was already paid, or has expired.");
            if (custId[0].equals(me.getId())) throw new IllegalArgumentException("You cannot pay your own cash out.");
            User cust = users.findById(custId[0]).orElseThrow(() -> new IllegalArgumentException("Customer not found."));
            // A super admin has no personal wallet balance: the money simply stays free in the main account, where the
            // super admin can withdraw it. A normal admin (agent) is credited in their own wallet and withdraws from there.
            boolean superAgent = "SUPER_ADMIN".equals(me.getRole());
            long after = superAgent ? 0L : wallet.credit(me.getId(), amount[0]);
            wallet.insertEntry(me.getId(), "CASHOUT_PAID", amount[0], after,
                    "Paid cash to " + cust.getFullName() + " (cash out)" + (superAgent ? " - kept in the main account" : ""),
                    cust.getId(), cust.getFullName(), null, me.getId());
            if ("AGENT".equals(me.getRole())) {
                commission[0] = fee - dwShare(amount[0], fee);   // the agent keeps the fee, minus DeenWallet's share on large cash outs
                if (commission[0] > 0) {
                    long afterCommission = wallet.credit(me.getId(), commission[0]);
                    wallet.insertEntry(me.getId(), "CASHOUT_COMMISSION", commission[0], afterCommission, "Commission on a cash out of " + money(amount[0]),
                            cust.getId(), cust.getFullName(), null, me.getId());
                }
            }
            sweeps.accrue("co-" + cashId[0], WalletSweepService.MAIN, amount[0] + fee, "Cash out " + cashId[0]);
        });
        User cust = users.findById(custId[0]).orElse(null);
        String name = cust == null ? "the customer" : cust.getFullName();
        log.info("Cash out {} paid by {}: {} minor units to customer {}", cashId[0], me.getEmail(), amount[0], custId[0]);
        audit.record(me, "WALLET", "CASHOUT_PAID", "Paid " + money(amount[0]) + " cash to a customer (cash out)", custId[0], name, null, null);
        if ("AGENT".equals(me.getRole())) {
            wallet.agentNotice(me.getId(), "Cash out paid", "You paid a customer's cash out. The amount and your commission were added to your wallet.", new String[][] {
                    {"Customer", name}, {"Cash paid", money(amount[0])}, {"Your commission", money(commission[0])},
                    {"Wallet balance", money(wallet.agentBalanceMinor(me.getId()))}});
        }
        try {
            String msg = money(amount[0]) + " was paid to you in cash by a DeenWallet agent. Thank you for using DeenWallet Transfer.";
            notifications.create(custId[0], "WALLET_SPEND", "DEBIT - Cash out paid", msg, null, null);
            push.sendToUser(custId[0], "DEBIT - Cash out paid", msg, Map.of("type", "WALLET_SPEND"));
        } catch (RuntimeException e) {
            log.warn("Could not tell the customer about cash out {}: {}", cashId[0], e.toString());
        }
        return new Paid(name, amount[0], commission[0]);
    }

    // Cash Out menu of the Admin app (super admin)
    private static Map<String, Object> bucket(long count, long amount, long fee) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("count", count);
        m.put("amountMinor", amount);
        m.put("feeMinor", fee);
        return m;
    }

    private static long num(Object o) {
        return o == null ? 0L : ((Number) o).longValue();
    }

    /** Totals by status, paid volume for today / 7 days / 30 days (UTC day), and the agents who paid the most in the last 30 days. */
    @SuppressWarnings("unchecked")
    public Map<String, Object> adminSummary(String period) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("period", com.glr.deenwallet.admin.StatsPeriod.normalize(period));
        Instant since = com.glr.deenwallet.admin.StatsPeriod.start(period);
        for (String st : List.of("OPEN", "PAID", "CANCELLED", "EXPIRED")) out.put(st.toLowerCase(), bucket(0, 0, 0));
        for (Object[] r : (List<Object[]>) em.createNativeQuery("SELECT status, COUNT(*), COALESCE(SUM(amount_minor), 0), COALESCE(SUM(fee_minor), 0) "
                + "FROM wallet_cashouts WHERE status = 'OPEN' OR COALESCE(paid_at, closed_at, expires_at, created_at) >= :since GROUP BY status")
                .setParameter("since", since).getResultList()) {
            out.put(String.valueOf(r[0]).toLowerCase(), bucket(num(r[1]), num(r[2]), num(r[3])));
        }
        Object[] p = (Object[]) em.createNativeQuery("SELECT "
                + "COUNT(*) FILTER (WHERE paid_at >= date_trunc('day', now())), COALESCE(SUM(amount_minor) FILTER (WHERE paid_at >= date_trunc('day', now())), 0), "
                + "COUNT(*) FILTER (WHERE paid_at >= now() - interval '7 days'), COALESCE(SUM(amount_minor) FILTER (WHERE paid_at >= now() - interval '7 days'), 0), "
                + "COUNT(*) FILTER (WHERE paid_at >= now() - interval '30 days'), COALESCE(SUM(amount_minor) FILTER (WHERE paid_at >= now() - interval '30 days'), 0) "
                + "FROM wallet_cashouts WHERE status = 'PAID'").getSingleResult();
        out.put("today", bucket(num(p[0]), num(p[1]), 0));
        out.put("week", bucket(num(p[2]), num(p[3]), 0));
        out.put("month", bucket(num(p[4]), num(p[5]), 0));
        List<Map<String, Object>> agents = new ArrayList<>();
        for (Object[] r : (List<Object[]>) em.createNativeQuery("SELECT u.full_name, COUNT(*), COALESCE(SUM(c.amount_minor), 0) FROM wallet_cashouts c "
                + "JOIN users u ON u.id = c.agent_id WHERE c.status = 'PAID' AND c.paid_at >= now() - interval '30 days' "
                + "GROUP BY u.id, u.full_name ORDER BY SUM(c.amount_minor) DESC LIMIT 10").getResultList()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", r[0] == null ? "Admin" : String.valueOf(r[0]));
            m.put("count", num(r[1]));
            m.put("amountMinor", num(r[2]));
            agents.add(m);
        }
        out.put("agents", agents);
        return out;
    }

    /** One page (25) of cash outs, newest first. status is ALL, OPEN, PAID, CANCELLED or EXPIRED; q searches the customer's name, phone or email. */
    @SuppressWarnings("unchecked")
    public Map<String, Object> adminList(String status, String q, int page) {
        String st = status == null ? "ALL" : status.trim().toUpperCase();
        if (!List.of("ALL", "OPEN", "PAID", "CANCELLED", "EXPIRED").contains(st)) st = "ALL";
        String term = q == null ? "" : q.trim();
        if (term.length() > 40) term = term.substring(0, 40);
        int pg = Math.max(0, Math.min(page, 10_000));
        StringBuilder sql = new StringBuilder("SELECT c.id, c.created_at, c.status, c.amount_minor, c.fee_minor, cu.full_name, cu.phone, au.full_name, c.paid_at, c.closed_at, c.expires_at "
                + "FROM wallet_cashouts c JOIN users cu ON cu.id = c.customer_id LEFT JOIN users au ON au.id = c.agent_id WHERE 1 = 1");
        if (!"ALL".equals(st)) sql.append(" AND c.status = :st");
        if (!term.isEmpty()) sql.append(" AND (cu.full_name ILIKE :q ESCAPE '\\' OR cu.phone ILIKE :q ESCAPE '\\' OR cu.email ILIKE :q ESCAPE '\\')");
        sql.append(" ORDER BY c.created_at DESC LIMIT 26 OFFSET :off");
        var query = em.createNativeQuery(sql.toString());
        if (!"ALL".equals(st)) query.setParameter("st", st);
        if (!term.isEmpty()) query.setParameter("q", "%" + term.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%");
        query.setParameter("off", pg * 25);
        List<Object[]> rows = query.getResultList();
        List<Map<String, Object>> items = new ArrayList<>();
        for (int i = 0; i < rows.size() && i < 25; i++) {
            Object[] r = rows.get(i);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", String.valueOf(r[0]));
            m.put("createdAt", instant(r[1]));
            m.put("status", String.valueOf(r[2]));
            m.put("amountMinor", num(r[3]));
            m.put("feeMinor", num(r[4]));
            m.put("customerName", r[5] == null ? "Customer" : String.valueOf(r[5]));
            m.put("customerPhone", r[6] == null ? "" : String.valueOf(r[6]));
            m.put("agentName", r[7] == null ? null : String.valueOf(r[7]));
            m.put("paidAt", instant(r[8]));
            m.put("closedAt", instant(r[9]));
            m.put("expiresAt", instant(r[10]));
            items.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("hasMore", rows.size() > 25);
        out.put("page", pg);
        return out;
    }

    /** A super admin closes a request that is still open and returns the held money to the customer (for example a customer who lost their phone). */
    public void adminCancel(User me, UUID id, String pin) {
        if (me == null || !"SUPER_ADMIN".equals(me.getRole())) throw new IllegalArgumentException("Only a super admin can cancel a cash out.");
        wallet.verifyPin(me, pin);
        Object cust = null;
        try {
            cust = em.createNativeQuery("SELECT CAST(customer_id AS text) FROM wallet_cashouts WHERE id = :id").setParameter("id", id).getSingleResult();
        } catch (RuntimeException ignored) {
            // not found: handled below
        }
        Boolean done = tx.execute(st -> close(id, null, "CANCELLED", "Cash out cancelled by DeenWallet - money returned"));
        if (!Boolean.TRUE.equals(done)) throw new IllegalArgumentException("This cash out is no longer open.");
        UUID customerId = cust == null ? null : UUID.fromString(String.valueOf(cust));
        audit.record(me, "WALLET", "CASHOUT_CANCELLED", "Cancelled an open cash out and returned the money to the customer", customerId, null, null, null);
        if (customerId != null) {
            try {
                String msg = "Your cash out request was cancelled by DeenWallet and the money is back in your balance.";
                notifications.create(customerId, "WALLET_REFUND", "CREDIT - Cash out cancelled", msg, null, null);
                push.sendToUser(customerId, "CREDIT - Cash out cancelled", msg, Map.of("type", "WALLET_REFUND"));
            } catch (RuntimeException e) {
                log.warn("Could not tell the customer about the cancelled cash out {}: {}", id, e.toString());
            }
        }
    }
}
