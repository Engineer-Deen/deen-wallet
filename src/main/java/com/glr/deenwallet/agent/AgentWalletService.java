package com.glr.deenwallet.agent;

import com.glr.deenwallet.otp.OtpService;
import com.glr.deenwallet.user.User;
import com.glr.deenwallet.user.UserRepository;
import com.glr.deenwallet.wallet.WalletMonimeApi;
import com.glr.deenwallet.wallet.WalletService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** DeenWallet Agents: the agent's own wallet screen: balance, today's cash outs, history, and the agent's PIN. Approved agents only. */
@Service
public class AgentWalletService {

    private static final int PAGE = 25;

    @PersistenceContext
    private EntityManager em;

    private final UserRepository users;
    private final PasswordEncoder encoder;

    private final WalletMonimeApi monimeApi;
    private final WalletService walletService;
    private final OtpService otp;

    public AgentWalletService(UserRepository users, PasswordEncoder encoder, WalletMonimeApi monimeApi, WalletService walletService, OtpService otp) {
        this.otp = otp;
        this.users = users;
        this.encoder = encoder;
        this.monimeApi = monimeApi;
        this.walletService = walletService;
    }

    public WalletService.Options withdrawOptions(UUID userId) {
        requireApproved(userId);
        return walletService.options();
    }

    public WalletService.Lookup withdrawLookup(UUID userId, String method, String providerId, String destination) {
        requireApproved(userId);
        User u = users.findById(userId).orElseThrow(() -> new IllegalArgumentException("Agent account not found."));
        return walletService.lookup(u, method, providerId, destination);
    }

    public WalletService.CustomerTarget cashInLookup(UUID userId, String to) {
        User u = users.findById(userId).orElseThrow(() -> new IllegalArgumentException("Agent account not found."));
        return walletService.lookupCustomerForCashIn(u, to);
    }

    public WalletService.CashInQuote cashInQuote(UUID userId, java.math.BigDecimal amount) {
        requireApproved(userId);
        long minor = amount == null ? 0L : amount.movePointRight(2).setScale(0, java.math.RoundingMode.HALF_UP).longValueExact();
        if (minor <= 0) throw new IllegalArgumentException("Enter an amount.");
        return WalletService.quoteCashIn(minor);
    }

    public Map<String, Object> cashIn(UUID userId, String to, java.math.BigDecimal amount, String pin, String requestId) {
        User u = users.findById(userId).orElseThrow(() -> new IllegalArgumentException("Agent account not found."));
        return walletService.cashIn(u, to, amount, pin, requestId);
    }

    /** The agent's mobile money number check (network and name on the number) before a withdrawal. */
    public WalletService.Detect detect(UUID userId, String phone) {
        requireApproved(userId);
        User u = users.findById(userId).orElseThrow(() -> new IllegalArgumentException("Agent account not found."));
        return walletService.detect(u, phone);
    }

    public Map<String, Object> withdraw(UUID userId, String method, String providerId, String destination, java.math.BigDecimal amount, String pin) {
        requireApproved(userId);
        User u = users.findById(userId).orElseThrow(() -> new IllegalArgumentException("Agent account not found."));
        return walletService.withdrawAgent(u, method, providerId, destination, amount, pin);
    }

    @SuppressWarnings("unchecked")
    private void requireApproved(UUID userId) {
        List<Object> st = em.createNativeQuery("SELECT status FROM agent_profiles WHERE user_id = :u").setParameter("u", userId).getResultList();
        if (st.isEmpty() || !"APPROVED".equals(String.valueOf(st.get(0)))) throw new IllegalStateException("Your agent account is not approved.");
    }

    private static long num(Object o) {
        return o == null ? 0L : ((Number) o).longValue();
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> wallet(UUID userId) {
        requireApproved(userId);
        User u = users.findById(userId).orElseThrow(() -> new IllegalArgumentException("Agent account not found."));
        List<Object> bal = em.createNativeQuery("SELECT balance_value FROM admin_wallets WHERE user_id = :u").setParameter("u", userId).getResultList();
        Object[] day = (Object[]) em.createNativeQuery("SELECT "
                + "COUNT(*) FILTER (WHERE kind = 'CASHOUT_PAID'), COALESCE(SUM(amount_value) FILTER (WHERE kind = 'CASHOUT_PAID'), 0), "
                + "COALESCE(SUM(amount_value) FILTER (WHERE kind IN ('CASHOUT_COMMISSION', 'CASHIN_COMMISSION', 'WAEC_COMMISSION', 'ABROAD_COMMISSION')), 0), "
                + "COUNT(*) FILTER (WHERE kind = 'CASHIN'), COALESCE(SUM(amount_value) FILTER (WHERE kind = 'CASHIN'), 0) "
                + "FROM wallet_entries WHERE user_id = :u AND created_at >= date_trunc('day', now())").setParameter("u", userId).getSingleResult();
        Object commissionTotal = em.createNativeQuery("SELECT COALESCE(SUM(amount_value), 0) FROM wallet_entries WHERE user_id = :u AND kind IN ('CASHOUT_COMMISSION', 'CASHIN_COMMISSION', 'WAEC_COMMISSION', 'ABROAD_COMMISSION')")
                .setParameter("u", userId).getSingleResult();
        List<Object> shop = em.createNativeQuery("SELECT shop_name, agent_code FROM agent_profiles WHERE user_id = :u").setParameter("u", userId).getResultList();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("fullName", u.getFullName());
        Object[] shopRow = shop.isEmpty() ? null : (Object[]) shop.get(0);
        m.put("shopName", shopRow == null || shopRow[0] == null ? "" : String.valueOf(shopRow[0]));
        m.put("agentCode", shopRow == null || shopRow[1] == null ? "" : String.valueOf(shopRow[1]));
        m.put("balanceMinor", bal.isEmpty() ? 0L : num(bal.get(0)));
        m.put("pinSet", u.getPinHash() != null && !u.getPinHash().isEmpty());
        m.put("todayCount", num(day[0]));
        m.put("todayCashMinor", num(day[1]));
        m.put("todayCommissionMinor", num(day[2]));
        m.put("todayCashInCount", num(day[3]));
        m.put("todayCashInMinor", num(day[4]));
        m.put("commissionTotalMinor", num(commissionTotal));
        m.put("canWithdraw", monimeApi.agentConfigured());
        m.put("withdrawFeePct", WalletService.withdrawFeePct());
        m.put("pendingWithdrawMinor", num(em.createNativeQuery("SELECT COALESCE(SUM(amount_value), 0) FROM wallet_withdrawals WHERE owner_user_id = :u AND status IN ('PENDING', 'REVIEW')").setParameter("u", userId).getSingleResult()));
        return m;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> history(UUID userId, int page) {
        requireApproved(userId);
        int p = Math.max(0, page);
        List<Object[]> rows = em.createNativeQuery("SELECT e.kind, e.amount_value, e.balance_after, e.note, e.counterparty_name, e.created_at, e.id, "
                        + "(SELECT CAST(t.id AS text) FROM agent_abroad_transfers t WHERE e.kind = 'ABROAD_SEND' AND t.agent_id = e.user_id AND t.created_at = e.created_at LIMIT 1) "
                        + "FROM wallet_entries e WHERE e.user_id = :u ORDER BY e.created_at DESC, e.id LIMIT :lim OFFSET :off")
                .setParameter("u", userId).setParameter("lim", PAGE + 1).setParameter("off", p * PAGE).getResultList();
        List<Map<String, Object>> items = new ArrayList<>();
        for (int i = 0; i < rows.size() && i < PAGE; i++) {
            Object[] r = rows.get(i);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("kind", r[0]);
            m.put("id", String.valueOf(r[6]));
            if (r[7] != null) m.put("transferId", String.valueOf(r[7]));
            m.put("receiptNo", "AG-" + (r[5] instanceof Timestamp t0 ? java.time.format.DateTimeFormatter.BASIC_ISO_DATE.withZone(java.time.ZoneOffset.UTC).format(t0.toInstant()) : "00000000")
                    + "-" + String.valueOf(r[6]).replace("-", "").substring(0, 8).toUpperCase());
            m.put("amountMinor", num(r[1]));
            m.put("balanceAfterMinor", num(r[2]));
            m.put("note", r[3]);
            m.put("customerName", r[4]);
            m.put("at", r[5] instanceof Timestamp ts ? ts.toInstant().toString() : String.valueOf(r[5]));
            items.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("hasMore", rows.size() > PAGE);
        return out;
    }

    /** Emails a 6-digit code for creating a PIN or for a forgotten PIN. */
    public void sendPinCode(UUID userId) {
        requireApproved(userId);
        User u = users.findById(userId).orElseThrow(() -> new IllegalArgumentException("Agent account not found."));
        otp.generateAndSend(u.getEmail());
    }

    /** Creates a PIN, or replaces a forgotten one, with the code that was emailed to the agent. */
    public void setPin(UUID userId, String code, String newPin) {
        requireApproved(userId);
        if (newPin == null || !newPin.matches("^\\d{4}$")) throw new IllegalArgumentException("The PIN must be 4 digits.");
        if (newPin.matches("^(\\d)\\1{3}$") || "1234".equals(newPin) || "4321".equals(newPin)) throw new IllegalArgumentException("Choose a PIN that is harder to guess.");
        User u = users.findById(userId).orElseThrow(() -> new IllegalArgumentException("Agent account not found."));
        if (code == null || !code.trim().matches("\\d{4,10}") || !otp.verify(u.getEmail(), code.trim())) {
            throw new IllegalArgumentException("That code is not correct or has expired.");
        }
        u.setPinHash(encoder.encode(newPin));
        u.setPinAttempts(0);
        users.save(u);
    }

    /** Checks the PIN for the app lock screen. Wrong PINs count like on any transaction. */
    public void checkPin(UUID userId, String pin) {
        requireApproved(userId);
        User u = users.findById(userId).orElseThrow(() -> new IllegalArgumentException("Agent account not found."));
        walletService.verifyPin(u, pin);
    }
}
