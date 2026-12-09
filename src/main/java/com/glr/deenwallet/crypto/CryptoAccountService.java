package com.glr.deenwallet.crypto;

import com.fasterxml.jackson.databind.JsonNode;
import com.glr.deenwallet.kyc.KycLimitService;
import com.glr.deenwallet.notification.NotificationService;
import com.glr.deenwallet.notification.PushNotificationService;
import com.glr.deenwallet.safety.MoneySafetyService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Crypto virtual accounts. A verified customer gets ONE HoneyCoin wallet (one deposit address on one network) and opens a
 * USDT account and/or a USDC account on it. Deposits are read from HoneyCoin (a webhook nudge, the screen being opened and a
 * background check) and written to a ledger; the balance of an account is the sum of its ledger rows.
 * A deposit is credited only when HoneyCoin says it was sent TO this wallet, is final, and is USDT or USDC.
 * Settings (deenwallet.env): CRYPTO_ACCOUNTS_ENABLED (default true), CRYPTO_WALLET_CHAIN (default MATIC = Polygon),
 * CRYPTO_REQUIRE_KYC (default true), HONEYCOIN_WEBHOOK_SECRET, CRYPTO_WEBHOOK_BASE_URL.
 */
@Service
public class CryptoAccountService {

    private static final Logger log = LoggerFactory.getLogger(CryptoAccountService.class);

    private static final Map<String, String> ASSETS = new LinkedHashMap<>();
    static {
        ASSETS.put("USDT", "Tether");
        ASSETS.put("USDC", "USD Coin");
    }
    private static final Map<String, String> CHAIN_NAMES = Map.of(
            "MATIC", "Polygon", "BSC", "BNB Smart Chain (BEP20)", "ARB", "Arbitrum One",
            "BASE", "Base", "ETH", "Ethereum (ERC20)", "OPTIMISM", "Optimism",
            "SOLANA", "Solana", "TRON", "Tron (TRC20)");
    private static final Set<String> FINAL_STATES = Set.of("success", "successful", "completed", "complete", "confirmed", "finalized", "done");

    private final HoneyCoinClient honey;
    private final KycLimitService kyc;
    private final MoneySafetyService safety;
    private final TransactionTemplate tx;
    private final NotificationService notifications;
    private final PushNotificationService push;

    @PersistenceContext
    private EntityManager em;

    @Value("${CRYPTO_ACCOUNTS_ENABLED:true}")
    private boolean enabled;
    @Value("${CRYPTO_WALLET_CHAIN:MATIC}")
    private String chain;
    @Value("${CRYPTO_WALLET_CHAINS:MATIC,BSC,BASE,ARB,ETH,OPTIMISM,SOLANA,TRON}")
    private String chainList;
    @Value("${CRYPTO_REQUIRE_KYC:true}")
    private boolean requireKyc;
    @Value("${HONEYCOIN_WEBHOOK_SECRET:}")
    private String webhookSecret;
    @Value("${CRYPTO_WEBHOOK_BASE_URL:https://api.deenwallapp.com}")
    private String webhookBase;

    private final Map<UUID, Object> userLocks = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastNudge = new ConcurrentHashMap<>();
    /** Webhooks are answered at once and the wallet is checked here, so HoneyCoin's 15 second limit is never hit. */
    private final ExecutorService hooks = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "honeycoin-wallet");
        t.setDaemon(true);
        return t;
    });

    public CryptoAccountService(HoneyCoinClient honey, KycLimitService kyc, MoneySafetyService safety, TransactionTemplate tx,
                                NotificationService notifications, PushNotificationService push) {
        this.honey = honey;
        this.kyc = kyc;
        this.safety = safety;
        this.tx = tx;
        this.notifications = notifications;
        this.push = push;
    }

    public static class CreateRequest {
        private String asset;
        private String chain;
        public String getAsset() { return asset; }
        public void setAsset(String v) { this.asset = v; }
        public String getChain() { return chain; }
        public void setChain(String v) { this.chain = v; }
    }

    // ---------- what the app shows ----------

    public Map<String, Object> config(UUID userId) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", enabled && honey.configured());
        m.put("chain", chain());
        m.put("chainName", chainName());
        m.put("chains", chainOptions(null, null));
        m.put("needsVerification", requireKyc && !kyc.isVerified(userId));
        List<Map<String, Object>> list = new ArrayList<>();
        for (Map.Entry<String, String> a : ASSETS.entrySet()) {
            Map<String, Object> o = new LinkedHashMap<>();
            boolean created = accountExists(userId, a.getKey());
            o.put("id", a.getKey());
            o.put("name", a.getValue());
            o.put("created", created);
            o.put("balance", created ? fmt(balanceMicro(userId, a.getKey())) : "0.00");
            list.add(o);
        }
        m.put("accounts", list);
        return m;
    }

    public Map<String, Object> createAccount(UUID userId, CreateRequest b) {
        requireEnabled();
        safety.requireOpenForCustomers();
        final String asset = parseAsset(b == null ? null : b.getAsset());
        if (requireKyc && !kyc.isVerified(userId)) {
            throw new IllegalStateException("Verify your identity (ID check) in Profile to open a crypto account.");
        }
        synchronized (userLocks.computeIfAbsent(userId, k -> new Object())) {
            if (accountExists(userId, asset)) return account(userId, asset, null);   // pressed twice: the account is already there
            Object[] w = walletRow(userId, chain());
            final UUID walletId = w == null ? openWallet(userId, chain()) : UUID.fromString(String.valueOf(w[0]));
            tx.executeWithoutResult(st -> em.createNativeQuery(
                            "INSERT INTO crypto_accounts (id, user_id, wallet_id, asset) VALUES (:i, :u, :w, :a)")
                    .setParameter("i", UUID.randomUUID()).setParameter("u", userId).setParameter("w", walletId)
                    .setParameter("a", asset).executeUpdate());
        }
        return account(userId, asset, null);
    }

    /** One account, shown for one network (chainId null = the default network). The balance is the total over all networks. */
    public Map<String, Object> account(UUID userId, String assetId, String chainId) {
        requireEnabled();
        final String asset = parseAsset(assetId);
        final String ch = parseChain(chainId);
        if (!accountExists(userId, asset)) throw new IllegalArgumentException("Open this account first.");
        nudgeAll(userId);
        Object[] w = walletRow(userId, ch);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("asset", asset);
        m.put("name", ASSETS.get(asset));
        m.put("chain", ch);
        m.put("chainName", CHAIN_NAMES.getOrDefault(ch, ch));
        m.put("chains", chainOptions(userId, asset));
        m.put("limits", Map.of("minSend", CryptoAccountTransferService.minSend().stripTrailingZeros().toPlainString(), "maxSend", CryptoAccountTransferService.maxSend().stripTrailingZeros().toPlainString(),
                "maxDay", CryptoAccountTransferService.maxDay().stripTrailingZeros().toPlainString()));
        m.put("fees", Map.of("send", feePercent(com.glr.deenwallet.settings.PlatformSettings.CFEE_SEND), "withdraw", feePercent(com.glr.deenwallet.settings.PlatformSettings.CFEE_WITHDRAW), "deposit", feePercent(com.glr.deenwallet.settings.PlatformSettings.CFEE_DEPOSIT)));
        m.put("hasAddress", w != null);
        m.put("address", w == null ? null : String.valueOf(w[2]));
        m.put("balance", fmt(balanceMicro(userId, asset)));
        m.put("history", history(userId, asset));
        return m;
    }

    /** Gives the customer a deposit address on another network (one HoneyCoin wallet per network). Safe to press twice. */
    public Map<String, Object> createAddress(UUID userId, String assetId, String chainId) {
        requireEnabled();
        safety.requireOpenForCustomers();
        final String asset = parseAsset(assetId);
        final String ch = parseChain(chainId);
        if (requireKyc && !kyc.isVerified(userId)) {
            throw new IllegalStateException("Verify your identity (ID check) in Profile to use crypto accounts.");
        }
        if (!accountExists(userId, asset)) throw new IllegalArgumentException("Open this account first.");
        synchronized (userLocks.computeIfAbsent(userId, k -> new Object())) {
            if (walletRow(userId, ch) == null) openWallet(userId, ch);
        }
        return account(userId, asset, ch);
    }

    /** Opens the HoneyCoin wallet on one network and starts listening for deposits. Caller holds the user lock. */
    private UUID openWallet(UUID userId, String ch) {
        HoneyCoinClient.WalletAddress a;
        try {
            a = honey.createWallet(ch);
        } catch (HoneyCoinClient.HoneyCoinException e) {
            log.warn("Could not open a {} crypto wallet for {}: {}", ch, userId, e.getMessage());
            throw new IllegalStateException("We could not open this network right now. Please try again in a moment.");
        }
        final UUID walletId = UUID.randomUUID();
        final String providerId = a.walletId();
        final String address = a.address();
        tx.executeWithoutResult(st -> em.createNativeQuery(
                        "INSERT INTO crypto_wallets (id, user_id, chain, provider_wallet_id, address) VALUES (:i, :u, :c, :p, :a)")
                .setParameter("i", walletId).setParameter("u", userId).setParameter("c", ch)
                .setParameter("p", providerId).setParameter("a", address).executeUpdate());
        subscribe(walletId, providerId, ch);
        return walletId;
    }

    /** The networks offered. For a customer and coin it also says whether the customer has an address there and how much of the coin is on that network. */
    private List<Map<String, Object>> chainOptions(UUID userId, String asset) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (String c : chains()) {
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("id", c);
            o.put("name", CHAIN_NAMES.getOrDefault(c, c));
            o.put("withdrawable", CryptoOrderService.offrampChainIds().contains(c));
            if (userId != null) {
                o.put("hasAddress", walletRow(userId, c) != null);
                o.put("balance", fmt(chainBalanceMicro(userId, asset, c)));
            }
            out.add(o);
        }
        return out;
    }

    /** What the customer holds of one coin on one network (each network has its own wallet). Money on hold for a transfer is already taken off. */
    private long chainBalanceMicro(UUID userId, String asset, String ch) {
        Number n = (Number) em.createNativeQuery("SELECT COALESCE(SUM(e.amount_micro), 0) FROM crypto_account_entries e JOIN crypto_wallets w ON w.id = e.wallet_id "
                        + "WHERE e.user_id = :u AND e.asset = :a AND w.chain = :c AND e.status <> 'FAILED'")
                .setParameter("u", userId).setParameter("a", asset).setParameter("c", ch).getSingleResult();
        return n.longValue();
    }

    /** The networks offered: the default one first, then the others from CRYPTO_WALLET_CHAINS that this server knows. */
    private List<String> chains() {
        List<String> out = new ArrayList<>();
        out.add(chain());
        if (chainList != null) {
            for (String p : chainList.split(",")) {
                String c = p.trim().toUpperCase();
                if (!c.isEmpty() && CHAIN_NAMES.containsKey(c) && !out.contains(c)) out.add(c);
            }
        }
        return out;
    }

    String parseChain(String c) {
        if (c == null || c.isBlank()) return chain();
        String s = c.trim().toUpperCase();
        if (!chains().contains(s)) throw new IllegalArgumentException("Choose one of the listed networks.");
        return s;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> history(UUID userId, String asset) {
        List<Object[]> rows = em.createNativeQuery(
                        "SELECT e.amount_micro, e.chain_tx_hash, e.from_address, e.created_at, w.chain, e.kind, e.status, e.to_address FROM crypto_account_entries e "
                                + "JOIN crypto_wallets w ON w.id = e.wallet_id WHERE e.user_id = :u AND e.asset = :a ORDER BY e.created_at DESC LIMIT 30")
                .setParameter("u", userId).setParameter("a", asset).getResultList();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object[] r : rows) {
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("kind", String.valueOf(r[5]));
            o.put("credit", ((Number) r[0]).longValue() > 0);   // money in (a deposit, or a fee given back)
            o.put("status", String.valueOf(r[6]));
            o.put("to", r[7] == null ? null : String.valueOf(r[7]));
            o.put("amount", fmt(Math.abs(((Number) r[0]).longValue())));
            o.put("hash", r[1] == null ? null : String.valueOf(r[1]));
            o.put("from", r[2] == null ? null : String.valueOf(r[2]));
            o.put("at", r[3] instanceof Timestamp ? ((Timestamp) r[3]).toInstant().toString() : String.valueOf(r[3]));
            String hc = r[4] == null ? "" : String.valueOf(r[4]);
            o.put("chainName", CHAIN_NAMES.getOrDefault(hc, hc));
            out.add(o);
        }
        return out;
    }

    // ---------- reading deposits from HoneyCoin ----------

    /** Re-reads every wallet of the customer (each network has its own), unless it was read in the last 20 seconds. */
    @SuppressWarnings("unchecked")
    private void nudgeAll(UUID userId) {
        List<Object> ids = em.createNativeQuery("SELECT CAST(id AS text) FROM crypto_wallets WHERE user_id = :u")
                .setParameter("u", userId).getResultList();
        for (Object id : ids) nudge(UUID.fromString(String.valueOf(id)));
    }

    /** Re-reads one wallet unless it was read in the last 20 seconds. */
    private void nudge(UUID walletId) {
        long now = System.currentTimeMillis();
        Long last = lastNudge.get(walletId);
        if (last != null && now - last < 20_000L) return;
        lastNudge.put(walletId, now);
        try {
            syncWallet(walletId);
        } catch (RuntimeException e) {
            log.warn("Could not read crypto wallet {}: {}", walletId, e.toString());
        }
    }

    /** Safe to run any number of times: a deposit is written once (unique provider transaction id). */
    @SuppressWarnings("unchecked")
    public void syncWallet(UUID walletId) {
        List<Object[]> w = em.createNativeQuery("SELECT CAST(user_id AS text), provider_wallet_id, address FROM crypto_wallets WHERE id = :i")
                .setParameter("i", walletId).getResultList();
        if (w.isEmpty()) return;
        final UUID userId = UUID.fromString(String.valueOf(w.get(0)[0]));
        final String providerWalletId = String.valueOf(w.get(0)[1]);
        final String address = String.valueOf(w.get(0)[2]);
        final boolean evm = address.startsWith("0x");   // 0x addresses are not case sensitive; Solana and Tron addresses are
        List<JsonNode> items = honey.walletTransactions(providerWalletId, 50);
        int understood = 0;
        for (JsonNode n : items) {
            String id = HoneyCoinClient.firstText(n, "transactionId", "id", "txId");
            String hash = HoneyCoinClient.firstText(n, "transactionHash", "txHash", "hash", "chainTxId");
            String to = HoneyCoinClient.firstText(n, "to", "recipient", "toAddress", "recipientAddress", "destination");
            if ((id == null && hash == null) || to == null) continue;
            understood++;
            if (!(evm ? to.equalsIgnoreCase(address) : to.equals(address))) continue;   // not a deposit into this wallet
            String from = HoneyCoinClient.firstText(n, "from", "sender", "fromAddress", "senderAddress");
            String status = HoneyCoinClient.firstText(n, "status", "state");
            if (status != null && !FINAL_STATES.contains(status.toLowerCase())) continue;   // still on its way: read again later
            String token = tokenOf(n);
            String amountText = HoneyCoinClient.firstText(n, "amount", "value");
            BigDecimal amount;
            try {
                amount = amountText == null ? null : new BigDecimal(amountText.trim());
            } catch (NumberFormatException e) {
                amount = null;
            }
            if (amount == null || amount.signum() <= 0) continue;
            if (token == null || !ASSETS.containsKey(token)) {
                safety.alertOnce("cryptowallettoken:" + (id != null ? id : hash), "CRYPTO_WALLET_OTHER_TOKEN", "Unsupported token arrived at a customer crypto wallet",
                        "A deposit of " + amountText + " " + (token == null ? "(unknown token)" : token) + " reached a customer's crypto wallet. Only USDT and USDC are credited. "
                                + "Check it in the HoneyCoin dashboard (transaction " + (id != null ? id : hash) + ").");
                continue;
            }
            credit(walletId, userId, token, amount, id != null ? id : hash, hash, from);
        }
        if (!items.isEmpty() && understood == 0) {
            safety.alertOnce("cryptowalletshape", "CRYPTO_WALLET_FORMAT", "Crypto wallet answer not understood",
                    "HoneyCoin answered the wallet transactions request in a shape this server does not recognise, so no deposit was credited. "
                            + "Check the sandbox answer for GET /wallets/transactions and tell the developer.");
        }
        tx.executeWithoutResult(st -> em.createNativeQuery("UPDATE crypto_wallets SET last_synced_at = now() WHERE id = :i")
                .setParameter("i", walletId).executeUpdate());
    }

    static String tokenOf(JsonNode n) {
        JsonNode t = n.get("token");
        String s = null;
        if (t != null && t.isObject()) s = HoneyCoinClient.firstText(t, "symbol", "name", "asset", "code");
        else if (t != null && !t.isNull()) s = t.asText();
        if (s == null || s.isBlank()) s = HoneyCoinClient.firstText(n, "symbol", "asset", "tokenSymbol", "currency");
        return s == null ? null : s.trim().toUpperCase();
    }

    /** True when this on-chain transaction is HoneyCoin returning the coin of one of this customer's failed withdrawals. */
    private boolean refundOfWithdrawal(UUID userId, String hash) {
        if (hash == null || hash.isBlank()) return false;
        Number n = (Number) em.createNativeQuery("SELECT COUNT(*) FROM crypto_withdrawals WHERE user_id = :u AND refund_tx_id IS NOT NULL AND lower(refund_tx_id) = lower(:h)")
                .setParameter("u", userId).setParameter("h", hash.trim()).getSingleResult();
        return n != null && n.longValue() > 0;
    }

    private void credit(UUID walletId, UUID userId, String asset, BigDecimal amount, String providerTxId, String hash, String from) {
        final long micro = amount.movePointRight(6).setScale(0, RoundingMode.DOWN).longValue();
        if (micro <= 0) return;
        final int[] added = new int[1];
        // DeenWallet's deposit fee (usual value 0). A coin that HoneyCoin returns after a failed withdrawal is never charged.
        final long fee = refundOfWithdrawal(userId, hash) ? 0L : feeMicro(com.glr.deenwallet.settings.PlatformSettings.CFEE_DEPOSIT, micro);
        tx.executeWithoutResult(st -> {
            added[0] = em.createNativeQuery(
                            "INSERT INTO crypto_account_entries (id, user_id, wallet_id, asset, kind, amount_micro, provider_tx_id, chain_tx_hash, from_address, status) "
                                    + "VALUES (:i, :u, :w, :a, 'DEPOSIT', :m, :p, CAST(:h AS text), CAST(:f AS text), 'CREDITED') ON CONFLICT (wallet_id, provider_tx_id) DO NOTHING")
                    .setParameter("i", UUID.randomUUID()).setParameter("u", userId).setParameter("w", walletId).setParameter("a", asset)
                    .setParameter("m", micro).setParameter("p", clip(providerTxId, 120)).setParameter("h", hash == null ? null : clip(hash, 140))
                    .setParameter("f", from == null ? null : clip(from, 120)).executeUpdate();
            if (added[0] > 0 && fee > 0) {
                em.createNativeQuery("INSERT INTO crypto_account_entries (id, user_id, wallet_id, asset, kind, amount_micro, provider_tx_id, status) "
                                + "VALUES (:i, :u, :w, :a, 'DEPOSIT_FEE', :m, :p, 'CREDITED') ON CONFLICT (wallet_id, provider_tx_id) DO NOTHING")
                        .setParameter("i", UUID.randomUUID()).setParameter("u", userId).setParameter("w", walletId).setParameter("a", asset)
                        .setParameter("m", -fee).setParameter("p", clip("dfee:" + providerTxId, 120)).executeUpdate();
            }
        });
        if (added[0] == 0) return;   // already written
        String shown = fmt(micro) + (fee > 0 ? " (fee " + fmt(fee) + ")" : "");
        try {
            notifications.create(userId, "CRYPTO_DEPOSIT", "Crypto deposit received",
                    "You received " + shown + " " + asset + " in your " + asset + " account.", null, clip(providerTxId, 24));
            push.sendToUser(userId, "Crypto deposit received", "You received " + shown + " " + asset + " in your " + asset + " account.",
                    Map.of("type", "CRYPTO_DEPOSIT", "asset", asset));
        } catch (RuntimeException e) {
            log.warn("Could not tell {} about a crypto deposit: {}", userId, e.toString());
        }
    }

    // ---------- HoneyCoin calls this ----------

    public void handleWebhook(String secretInPath, JsonNode body) {
        if (webhookSecret == null || webhookSecret.isBlank() || secretInPath == null
                || !MessageDigest.isEqual(webhookSecret.getBytes(StandardCharsets.UTF_8), secretInPath.getBytes(StandardCharsets.UTF_8))) {
            throw new SecurityException("Bad webhook secret");
        }
        hooks.execute(() -> {
            try {
                String providerWalletId = firstDeep(body, "walletId");
                String address = firstDeep(body, "address");
                UUID id = findWallet(providerWalletId, address);
                if (id != null) syncWallet(id);
            } catch (RuntimeException e) {
                log.warn("Could not process a HoneyCoin wallet webhook: {}", e.toString());   // the background check reads it anyway
            }
        });
    }

    private static String firstDeep(JsonNode body, String key) {
        String v = HoneyCoinClient.firstText(body, key);
        if (v == null) v = HoneyCoinClient.firstText(body.path("data"), key);
        return v;
    }

    @SuppressWarnings("unchecked")
    private UUID findWallet(String providerWalletId, String address) {
        List<Object> r = new ArrayList<>();
        if (providerWalletId != null) {
            r = em.createNativeQuery("SELECT CAST(id AS text) FROM crypto_wallets WHERE provider_wallet_id = :p").setParameter("p", providerWalletId).getResultList();
        }
        if (r.isEmpty() && address != null) {
            r = em.createNativeQuery("SELECT CAST(id AS text) FROM crypto_wallets WHERE lower(address) = lower(:a)").setParameter("a", address).getResultList();
        }
        return r.isEmpty() ? null : UUID.fromString(String.valueOf(r.get(0)));
    }

    private void subscribe(UUID walletId, String providerWalletId, String ch) {
        if (webhookSecret == null || webhookSecret.isBlank()) {
            log.warn("HONEYCOIN_WEBHOOK_SECRET is empty: wallet deposits are found by the background check only.");
            return;
        }
        try {
            String url = webhookBase.replaceAll("/+$", "") + "/api/v1/webhooks/honeycoin-wallet/" + webhookSecret;
            honey.subscribeWallet(providerWalletId, ch, url);
            tx.executeWithoutResult(st -> em.createNativeQuery("UPDATE crypto_wallets SET subscribed = true WHERE id = :i")
                    .setParameter("i", walletId).executeUpdate());
        } catch (RuntimeException e) {
            log.warn("Could not subscribe crypto wallet {} to deposit webhooks (it is retried): {}", walletId, e.toString());
        }
    }

    /** Every 2 minutes: reads wallets that were not read in the last 10 minutes, and retries missing webhook subscriptions. */
    @Scheduled(fixedDelay = 120_000, initialDelay = 110_000)
    @SuppressWarnings("unchecked")
    public void backgroundCheck() {
        if (!enabled || !honey.configured()) return;
        try {
            List<Object[]> rows = em.createNativeQuery(
                            "SELECT CAST(w.id AS text), w.provider_wallet_id, w.subscribed, w.chain FROM crypto_wallets w "
                                    + "WHERE EXISTS (SELECT 1 FROM crypto_accounts a WHERE a.user_id = w.user_id) "
                                    + "AND (w.last_synced_at IS NULL OR w.last_synced_at < now() - interval '10 minutes' OR w.subscribed = false) "
                                    + "ORDER BY COALESCE(w.last_synced_at, w.created_at) ASC LIMIT 60")
                    .getResultList();
            for (Object[] r : rows) {
                UUID id = UUID.fromString(String.valueOf(r[0]));
                try {
                    if (!Boolean.TRUE.equals(r[2])) subscribe(id, String.valueOf(r[1]), String.valueOf(r[3]));
                    syncWallet(id);
                } catch (RuntimeException e) {
                    log.warn("Background check of crypto wallet {} failed: {}", id, e.toString());
                }
            }
        } catch (RuntimeException e) {
            log.warn("Crypto wallet background check failed: {}", e.toString());
        }
    }

    // ---------- helpers ----------

    void requireEnabled() {
        if (!enabled || !honey.configured()) throw new IllegalStateException("Crypto accounts are not available right now.");
    }

    private String chain() { return chain == null || chain.isBlank() ? "MATIC" : chain.trim().toUpperCase(); }

    private String chainName() { return CHAIN_NAMES.getOrDefault(chain(), chain()); }

    boolean requiresKyc() { return requireKyc; }

    static String chainLabel(String c) { return CHAIN_NAMES.getOrDefault(c, c); }

    /** DeenWallet's fee on a coin amount, in micro units, rounded half up. The percent comes from Fees & Limits (usual value 0). */
    static long feeMicro(String key, long micro) {
        return BigDecimal.valueOf(micro).multiply(com.glr.deenwallet.settings.PlatformSettings.fraction(key)).setScale(0, RoundingMode.HALF_UP).longValueExact();
    }

    static String feePercent(String key) {
        return com.glr.deenwallet.settings.PlatformSettings.get(key).stripTrailingZeros().toPlainString();
    }

    static String parseAsset(String a) {
        String s = a == null ? "" : a.trim().toUpperCase();
        if (!ASSETS.containsKey(s)) throw new IllegalArgumentException("Choose USDT or USDC.");
        return s;
    }

    boolean accountExists(UUID userId, String asset) {
        Number n = (Number) em.createNativeQuery("SELECT COUNT(*) FROM crypto_accounts WHERE user_id = :u AND asset = :a")
                .setParameter("u", userId).setParameter("a", asset).getSingleResult();
        return n.longValue() > 0;
    }

    /** id, provider wallet id, address, subscribed - or null when the customer has no wallet on that network yet. */
    @SuppressWarnings("unchecked")
    Object[] walletRow(UUID userId, String ch) {
        List<Object[]> r = em.createNativeQuery("SELECT CAST(id AS text), provider_wallet_id, address, subscribed FROM crypto_wallets WHERE user_id = :u AND chain = :c")
                .setParameter("u", userId).setParameter("c", ch).getResultList();
        return r.isEmpty() ? null : r.get(0);
    }

    private long balanceMicro(UUID userId, String asset) {
        Number n = (Number) em.createNativeQuery("SELECT COALESCE(SUM(amount_micro), 0) FROM crypto_account_entries WHERE user_id = :u AND asset = :a AND status <> 'FAILED'")
                .setParameter("u", userId).setParameter("a", asset).getSingleResult();
        return n.longValue();
    }

    /** 12.5 -> "12.50", 0.000123 -> "0.000123" (up to 6 decimals, at least 2). */
    static String fmt(long micro) {
        BigDecimal b = BigDecimal.valueOf(micro).movePointLeft(6).stripTrailingZeros();
        if (b.scale() < 2) b = b.setScale(2);
        return b.toPlainString();
    }

    private static String clip(String s, int max) { return s == null ? null : (s.length() <= max ? s : s.substring(0, max)); }
}
