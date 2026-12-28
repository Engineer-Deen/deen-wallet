package com.glr.deenwallet.agent;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The API keys of approved partners. A key looks like dw_live_ followed by 40 letters and digits. Only its SHA-256 hash is stored,
 * so a key can be shown once, when it is created, and never again. Lookups are remembered for a few seconds, and the cache is cleared
 * when a key is revoked, so a revoked key stops working at once.
 */
@Service
public class BusinessApiKeyService {

    /** Who a valid key belongs to. */
    public record Auth(UUID keyId, UUID userId, String businessName, boolean live) { }

    public static final String PREFIX = "dw_live_";
    public static final String TEST_PREFIX = "dw_test_";
    private static final String ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
    private static final int KEY_CHARS = 40;
    private static final int MAX_ACTIVE_KEYS = 3;
    private static final long CACHE_MS = 10_000L;
    private static final long TOUCH_MS = 60_000L;
    private static final int RATE_MAX = 60;           // requests
    private static final long RATE_WINDOW_MS = 10_000L; // per 10 seconds, for each key
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final java.util.regex.Pattern SHAPE = java.util.regex.Pattern.compile("^dw_(live|test)_([a-z0-9]{12})_[A-Za-z0-9]{40}$");

    private record Cached(Auth auth, long at) { }

    private final ConcurrentHashMap<String, Cached> cache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Long> touched = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Deque<Long>> hits = new ConcurrentHashMap<>();

    @PersistenceContext
    private EntityManager em;

    private final TransactionTemplate tx;

    public BusinessApiKeyService(TransactionTemplate tx) {
        this.tx = tx;
    }

    private static String hash(String key) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The owner of this key, or null when the key is not valid (unknown, revoked, or the business is not approved or its account is blocked). */
    @SuppressWarnings("unchecked")
    public Auth authenticate(String raw, String accountId) {
        if (raw == null || accountId == null) return null;
        String key = raw.trim();
        java.util.regex.Matcher sh = SHAPE.matcher(key);
        if (!sh.matches()) return null;
        final String account = accountId.trim();
        if (!account.equals("acct_" + sh.group(2))) return null;   // the key belongs to another account
        String h = hash(key);
        long now = System.currentTimeMillis();
        Cached c = cache.get(h);
        if (c != null && now - c.at() < CACHE_MS) return c.auth();
        List<Object[]> rows = tx.execute(st -> em.createNativeQuery(
                "SELECT k.id, k.user_id, b.business_name, k.livemode FROM business_api_keys k "
                        + "JOIN business_accounts b ON b.user_id = k.user_id JOIN users u ON u.id = k.user_id "
                        + "WHERE k.key_hash = :h AND k.status = 'ACTIVE' AND b.status = 'APPROVED' AND u.active = true AND u.locked = false AND b.account_ref = :a")
                .setParameter("h", h).setParameter("a", account).getResultList());
        if (rows == null || rows.isEmpty()) { cache.remove(h); return null; }
        Object[] r = rows.get(0);
        Auth a = new Auth(UUID.fromString(String.valueOf(r[0])), UUID.fromString(String.valueOf(r[1])), String.valueOf(r[2]), Boolean.TRUE.equals(r[3]));
        if (cache.size() > 5000) cache.clear();
        cache.put(h, new Cached(a, now));
        touch(a.keyId(), now);
        return a;
    }

    /** Saves "last used" at most once a minute for each key. */
    private void touch(UUID keyId, long now) {
        Long last = touched.get(keyId);
        if (last != null && now - last < TOUCH_MS) return;
        touched.put(keyId, now);
        try {
            tx.executeWithoutResult(st -> em.createNativeQuery("UPDATE business_api_keys SET last_used_at = now() WHERE id = :i").setParameter("i", keyId).executeUpdate());
        } catch (RuntimeException ignored) {
            // "last used" is only a convenience
        }
    }

    /** False when this key has sent more than 60 requests in the last 10 seconds. */
    public boolean allow(UUID keyId) {
        long now = System.currentTimeMillis();
        Deque<Long> q = hits.computeIfAbsent(keyId, k -> new ArrayDeque<>());
        synchronized (q) {
            while (!q.isEmpty() && now - q.peekFirst() > RATE_WINDOW_MS) q.pollFirst();
            if (q.size() >= RATE_MAX) return false;
            q.addLast(now);
            return true;
        }
    }

    // ---- what the agent sees in the Agents app (Developer)

    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> list(UUID userId) {
        List<Object[]> rows = em.createNativeQuery("SELECT id, label, key_prefix, status, CAST(EXTRACT(EPOCH FROM last_used_at) * 1000 AS bigint), "
                + "CAST(EXTRACT(EPOCH FROM created_at) * 1000 AS bigint), CAST(EXTRACT(EPOCH FROM revoked_at) * 1000 AS bigint), livemode "
                + "FROM business_api_keys WHERE user_id = :u ORDER BY created_at DESC LIMIT 20").setParameter("u", userId).getResultList();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object[] r : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", String.valueOf(r[0]));
            m.put("label", r[1]);
            m.put("prefix", r[2]);
            m.put("status", r[3]);
            m.put("lastUsedAt", r[4] == null ? null : ((Number) r[4]).longValue());
            m.put("createdAt", ((Number) r[5]).longValue());
            m.put("revokedAt", r[6] == null ? null : ((Number) r[6]).longValue());
            m.put("live", Boolean.TRUE.equals(r[7]));
            out.add(m);
        }
        return out;
    }

    /** Makes a key. The full key is in the answer once and cannot be read again. */
    public Map<String, Object> create(UUID userId, String label, boolean test) {
        String name = label == null ? "" : label.replaceAll("[\\p{Cntrl}<>]", " ").trim().replaceAll("\\s+", " ");
        if (name.isEmpty()) name = "My key";
        if (name.length() > 60) name = name.substring(0, 60).trim();
        final String fName = name;
        final String acct = accountRef(userId);
        StringBuilder sb = new StringBuilder(test ? TEST_PREFIX : PREFIX).append(acct.substring(5)).append('_');
        final int head = sb.length();
        for (int i = 0; i < KEY_CHARS; i++) sb.append(ALPHABET.charAt(RANDOM.nextInt(ALPHABET.length())));
        final String key = sb.toString();
        final UUID id = UUID.randomUUID();
        tx.executeWithoutResult(st -> {
            requireApproved(userId);
            // Lock the business row so two requests cannot both pass the count.
            em.createNativeQuery("SELECT user_id FROM business_accounts WHERE user_id = :u FOR UPDATE").setParameter("u", userId).getResultList();
            long active = ((Number) em.createNativeQuery("SELECT COUNT(*) FROM business_api_keys WHERE user_id = :u AND status = 'ACTIVE' AND livemode = :lm")
                    .setParameter("u", userId).setParameter("lm", !test).getSingleResult()).longValue();
            if (active >= MAX_ACTIVE_KEYS) throw new IllegalStateException("You already have " + MAX_ACTIVE_KEYS + " active keys. Revoke one you no longer use first.");
            em.createNativeQuery("INSERT INTO business_api_keys (id, user_id, label, key_prefix, key_hash, livemode) VALUES (:i, :u, :l, :p, :h, :lm)")
                    .setParameter("i", id).setParameter("u", userId).setParameter("l", fName)
                    .setParameter("p", key.substring(0, head + 4)).setParameter("h", hash(key)).setParameter("lm", !test).executeUpdate();
        });
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id.toString());
        m.put("label", fName);
        m.put("key", key);
        m.put("prefix", key.substring(0, head + 4));
        return m;
    }

    /** The business's Account ID (acct_ and 12 letters or digits), made the first time it is needed. */
    @SuppressWarnings("unchecked")
    public String accountRef(UUID userId) {
        for (int tries = 0; tries < 5; tries++) {
            String found = tx.execute(st -> {
                requireApproved(userId);
                List<Object> r = em.createNativeQuery("SELECT account_ref FROM business_accounts WHERE user_id = :u FOR UPDATE").setParameter("u", userId).getResultList();
                if (r.isEmpty()) throw new IllegalStateException("Your Developer account is not active.");
                if (r.get(0) != null) return String.valueOf(r.get(0));
                StringBuilder sb = new StringBuilder("acct_");
                String chars = "abcdefghijklmnopqrstuvwxyz0123456789";
                for (int i = 0; i < 12; i++) sb.append(chars.charAt(RANDOM.nextInt(chars.length())));
                try {
                    em.createNativeQuery("UPDATE business_accounts SET account_ref = :a WHERE user_id = :u").setParameter("a", sb.toString()).setParameter("u", userId).executeUpdate();
                    em.flush();
                } catch (RuntimeException clash) {
                    return null;   // the id is already taken by another business: try another
                }
                return sb.toString();
            });
            if (found != null) return found;
        }
        throw new IllegalStateException("Could not make an Account ID. Please try again.");
    }

    public Map<String, Object> credentials(UUID userId) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("accountId", accountRef(userId));
        m.put("apiBase", "https://api.deenwallapp.com/v1");
        return m;
    }

    @SuppressWarnings("unchecked")
    public void revoke(UUID userId, UUID keyId) {
        List<Object> hashes = tx.execute(st -> {
            List<Object> h = em.createNativeQuery("SELECT key_hash FROM business_api_keys WHERE id = :i AND user_id = :u AND status = 'ACTIVE'")
                    .setParameter("i", keyId).setParameter("u", userId).getResultList();
            if (h.isEmpty()) throw new IllegalArgumentException("That key was not found or is already revoked.");
            em.createNativeQuery("UPDATE business_api_keys SET status = 'REVOKED', revoked_at = now() WHERE id = :i").setParameter("i", keyId).executeUpdate();
            return h;
        });
        if (hashes != null) for (Object h : hashes) cache.remove(String.valueOf(h));
    }

    private void requireApproved(UUID userId) {
        @SuppressWarnings("unchecked")
        List<Object> st = em.createNativeQuery("SELECT status FROM business_accounts WHERE user_id = :u").setParameter("u", userId).getResultList();
        if (st.isEmpty() || !"APPROVED".equals(String.valueOf(st.get(0)))) throw new IllegalStateException("Your Developer account is not active.");
    }
}
