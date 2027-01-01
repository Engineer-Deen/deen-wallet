package com.glr.deenwallet.agent;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Webhooks of the Partner API. When a deposit is paid, a signed message is queued (in the same database transaction that credits the business
 * wallet) and sent to the partner's https address by a background job. A message that is not answered with 2xx is retried 8 times over about a
 * day, then marked FAILED. Every message carries "DeenWallet-Signature: t=<unix time>,v1=<HMAC-SHA256 of t + "." + body with the webhook secret>".
 */
@Service
public class BusinessWebhookService {

    private static final Logger log = LoggerFactory.getLogger(BusinessWebhookService.class);
    /** Minutes to wait after the 1st, 2nd, ... failed attempt. */
    private static final int[] BACKOFF_MIN = {1, 5, 30, 120, 360, 720, 1440};
    private static final int MAX_ATTEMPTS = BACKOFF_MIN.length + 1;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build();

    @PersistenceContext
    private EntityManager em;

    private final TransactionTemplate tx;

    public BusinessWebhookService(TransactionTemplate tx) {
        this.tx = tx;
    }

    // ---- what the agent sees and sets in the Developer screen

    @SuppressWarnings("unchecked")
    public Map<String, Object> view(UUID userId) {
        List<Object[]> a = em.createNativeQuery("SELECT webhook_url FROM business_accounts WHERE user_id = :u").setParameter("u", userId).getResultList();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("url", a.isEmpty() || a.get(0) == null ? null : String.valueOf(a.get(0)));

        return m;
    }

    /** Saves the address. The first time, a signing secret is made. The address must be https and must not point at a private network. */
    public Map<String, Object> setUrl(UUID userId, String url) {
        final String u = url == null ? "" : url.trim();
        if (!u.isEmpty()) checkUrl(u);
        tx.executeWithoutResult(st -> {
            requireApproved(userId);
            em.createNativeQuery("UPDATE business_accounts SET webhook_url = :w, updated_at = now() WHERE user_id = :u")
                    .setParameter("w", u.isEmpty() ? null : u).setParameter("u", userId).executeUpdate();
            if (!u.isEmpty()) {
                em.createNativeQuery("UPDATE business_accounts SET webhook_secret = :s WHERE user_id = :u AND webhook_secret IS NULL")
                        .setParameter("s", newSecret()).setParameter("u", userId).executeUpdate();
            }
        });
        return view(userId);
    }

    /** The signing secret (made if missing). With rotate, a new one replaces the old one at once. */
    @SuppressWarnings("unchecked")
    public String secret(UUID userId, boolean rotate) {
        return tx.execute(st -> {
            requireApproved(userId);
            if (rotate) {
                em.createNativeQuery("UPDATE business_accounts SET webhook_secret = :s WHERE user_id = :u").setParameter("s", newSecret()).setParameter("u", userId).executeUpdate();
            } else {
                em.createNativeQuery("UPDATE business_accounts SET webhook_secret = :s WHERE user_id = :u AND webhook_secret IS NULL").setParameter("s", newSecret()).setParameter("u", userId).executeUpdate();
            }
            List<Object> r = em.createNativeQuery("SELECT webhook_secret FROM business_accounts WHERE user_id = :u").setParameter("u", userId).getResultList();
            return String.valueOf(r.get(0));
        });
    }

    /** Queues a test message so the partner can check their endpoint and signature. */
    public void sendTest(UUID userId) {
        tx.executeWithoutResult(st -> {
            requireApproved(userId);
            if (!queue(userId, "webhook.test", null, "{\"id\":\"" + UUID.randomUUID() + "\",\"type\":\"webhook.test\",\"data\":{\"message\":\"This is a test from DeenWallet Transfer.\"}}")) {
                throw new IllegalStateException("Save your webhook address first.");
            }
        });
    }

    /** Queues a message for the business if it has a webhook address. Joins the caller's transaction. False when there is no address. */
    public boolean queue(UUID userId, String type, UUID depositId, String payload) {
        @SuppressWarnings("unchecked")
        List<Object> w = em.createNativeQuery("SELECT webhook_url FROM business_accounts WHERE user_id = :u AND webhook_url IS NOT NULL AND webhook_secret IS NOT NULL")
                .setParameter("u", userId).getResultList();
        if (w.isEmpty()) return false;
        em.createNativeQuery("INSERT INTO business_webhook_events (id, user_id, event_type, deposit_id, payload) VALUES (:i, :u, :t, :d, :p)")
                .setParameter("i", UUID.randomUUID()).setParameter("u", userId).setParameter("t", type).setParameter("d", depositId).setParameter("p", payload).executeUpdate();
        return true;
    }

    /** Queues the "deposit paid" message. livemode tells the partner whether it was a real or a test deposit. */
    public boolean queueDepositCompleted(UUID userId, UUID depositId, boolean live, String reference, String description, String customerName,
                                         long amountMinor, long feeMinor, long netMinor) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", depositId.toString());
        data.put("reference", reference);
        data.put("description", description);
        data.put("customerName", customerName);
        data.put("currency", "SLE");
        data.put("amount", java.math.BigDecimal.valueOf(amountMinor, 2));
        data.put("fee", java.math.BigDecimal.valueOf(feeMinor, 2));
        data.put("net", java.math.BigDecimal.valueOf(netMinor, 2));
        data.put("status", "completed");
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("id", UUID.randomUUID().toString());
        event.put("type", "deposit.completed");
        event.put("createdAt", java.time.Instant.now().toString());
        event.put("livemode", live);
        event.put("data", data);
        try {
            return queue(userId, "deposit.completed", depositId, new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(event));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    // ---- the events dashboard in the Developer screen: totals, deliveries, one delivery in full, and resend

    @SuppressWarnings("unchecked")
    public Map<String, Object> summary(UUID userId, int days) {
        int d = days <= 1 ? 1 : (days <= 7 ? 7 : 30);
        String since = " AND created_at >= now() - (CAST(:d AS integer) * interval '1 day')";
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("days", d);
        List<Object[]> byType = em.createNativeQuery("SELECT event_type, count(*) FROM business_webhook_events WHERE user_id = :u" + since
                + " GROUP BY event_type ORDER BY count(*) DESC").setParameter("u", userId).setParameter("d", d).getResultList();
        List<Map<String, Object>> types = new ArrayList<>();
        long total = 0;
        for (Object[] r : byType) {
            long n = ((Number) r[1]).longValue();
            total += n;
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("type", r[0]);
            e.put("count", n);
            types.add(e);
        }
        List<Object[]> byCode = em.createNativeQuery("SELECT COALESCE(CAST(last_status AS varchar), 'none'), count(*) FROM business_webhook_events WHERE user_id = :u" + since
                + " AND (status <> 'PENDING' OR attempts > 0) GROUP BY 1 ORDER BY 2 DESC").setParameter("u", userId).setParameter("d", d).getResultList();
        List<Map<String, Object>> codes = new ArrayList<>();
        for (Object[] r : byCode) {
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("code", r[0]);
            e.put("count", ((Number) r[1]).longValue());
            codes.add(e);
        }
        long notDelivered = ((Number) em.createNativeQuery("SELECT count(*) FROM business_webhook_events WHERE user_id = :u" + since
                + " AND (status = 'FAILED' OR (status = 'PENDING' AND attempts > 0))").setParameter("u", userId).setParameter("d", d).getSingleResult()).longValue();
        m.put("total", total);
        m.put("byEvent", types);
        m.put("byStatus", codes);
        m.put("notDelivered", notDelivered);
        return m;
    }

    /** One page of deliveries, newest first. status: delivered, failed, retrying or empty for all. */
    @SuppressWarnings("unchecked")
    public Map<String, Object> events(UUID userId, int limit, int offset, String type, String status) {
        int n = Math.max(1, Math.min(50, limit));
        StringBuilder w = new StringBuilder("user_id = :u");
        boolean byType = type != null && !type.isBlank();
        if (byType) w.append(" AND event_type = :t");
        if ("delivered".equals(status)) w.append(" AND status = 'DELIVERED'");
        else if ("failed".equals(status)) w.append(" AND status = 'FAILED'");
        else if ("retrying".equals(status)) w.append(" AND status = 'PENDING'");
        var q = em.createNativeQuery("SELECT id, event_type, status, attempts, last_status, last_error, CAST(EXTRACT(EPOCH FROM created_at) * 1000 AS bigint) "
                + "FROM business_webhook_events WHERE " + w + " ORDER BY created_at DESC LIMIT :l OFFSET :o");
        q.setParameter("u", userId).setParameter("l", n + 1).setParameter("o", Math.max(0, offset));
        if (byType) q.setParameter("t", type.trim());
        List<Object[]> rows = q.getResultList();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object[] r : rows.size() > n ? rows.subList(0, n) : rows) out.add(row(r));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("data", out);
        m.put("hasMore", rows.size() > n);
        return m;
    }

    private static Map<String, Object> row(Object[] r) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("id", String.valueOf(r[0]));
        e.put("type", r[1]);
        e.put("status", r[2]);
        e.put("attempts", ((Number) r[3]).intValue());
        e.put("httpStatus", r[4] == null ? null : ((Number) r[4]).intValue());
        e.put("error", r[5]);
        e.put("createdAt", ((Number) r[6]).longValue());
        return e;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> event(UUID userId, String id) {
        List<Object[]> rows = em.createNativeQuery("SELECT id, event_type, status, attempts, last_status, last_error, CAST(EXTRACT(EPOCH FROM created_at) * 1000 AS bigint), "
                + "CAST(EXTRACT(EPOCH FROM delivered_at) * 1000 AS bigint), CAST(EXTRACT(EPOCH FROM next_attempt_at) * 1000 AS bigint), payload "
                + "FROM business_webhook_events WHERE id = :i AND user_id = :u").setParameter("i", UUID.fromString(id)).setParameter("u", userId).getResultList();
        if (rows.isEmpty()) throw new IllegalArgumentException("Message not found.");
        Object[] r = rows.get(0);
        Map<String, Object> e = row(r);
        e.put("deliveredAt", r[7] == null ? null : ((Number) r[7]).longValue());
        e.put("nextAttemptAt", "PENDING".equals(String.valueOf(r[2])) && r[8] != null ? ((Number) r[8]).longValue() : null);
        e.put("payload", r[9]);
        return e;
    }

    /** Sends a message again (a failed or delivered one) from the start. The receiver gets the same event id, so it can recognise it. */
    public void resend(UUID userId, String id) {
        Integer n = tx.execute(st -> em.createNativeQuery("UPDATE business_webhook_events SET status = 'PENDING', attempts = 0, next_attempt_at = now(), last_error = NULL, delivered_at = NULL "
                + "WHERE id = :i AND user_id = :u AND status <> 'PENDING'").setParameter("i", UUID.fromString(id)).setParameter("u", userId).executeUpdate());
        if (n == null || n == 0) throw new IllegalStateException("This message is already being sent.");
    }

    // ---- more events for the partner: a deposit was created, a withdrawal was created, completed or failed

    private boolean queueEvent(UUID userId, String type, UUID depositId, boolean live, Map<String, Object> data) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("id", UUID.randomUUID().toString());
        event.put("type", type);
        event.put("createdAt", java.time.Instant.now().toString());
        event.put("livemode", live);
        event.put("data", data);
        try {
            return queue(userId, type, depositId, new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(event));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    /** "deposit.created": a deposit was made and is waiting for the customer. Joins the caller's transaction. */
    public void queueDepositCreated(UUID userId, UUID depositId, boolean live, String reference, String description, String customerName, long amountMinor) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", depositId.toString());
        data.put("reference", reference);
        data.put("description", description);
        data.put("customerName", customerName);
        data.put("currency", "SLE");
        data.put("amount", java.math.BigDecimal.valueOf(amountMinor, 2));
        data.put("status", "pending");
        queueEvent(userId, "deposit.created", depositId, live, data);
    }

    /** "withdrawal.created", "withdrawal.completed" or "withdrawal.failed". Never breaks the withdrawal. */
    @SuppressWarnings("unchecked")
    public void queueWithdrawal(UUID withdrawalId, String type) {
        try {
            tx.executeWithoutResult(st -> {
                List<Object[]> rows = em.createNativeQuery("SELECT user_id, amount_minor, fee_minor, method, failure_reason FROM business_withdrawals WHERE id = :i")
                        .setParameter("i", withdrawalId).getResultList();
                if (rows.isEmpty()) return;
                Object[] r = rows.get(0);
                Map<String, Object> data = new LinkedHashMap<>();
                data.put("id", withdrawalId.toString());
                data.put("currency", "SLE");
                data.put("amount", java.math.BigDecimal.valueOf(((Number) r[1]).longValue(), 2));
                data.put("fee", java.math.BigDecimal.valueOf(((Number) r[2]).longValue(), 2));
                data.put("method", "bank".equals(String.valueOf(r[3])) ? "bank" : "mobile_money");
                data.put("status", type.substring(type.indexOf('.') + 1));
                if ("withdrawal.failed".equals(type)) data.put("reason", r[4]);
                queueEvent(UUID.fromString(String.valueOf(r[0])), type, null, true, data);
            });
        } catch (RuntimeException e) {
            log.warn("Webhook {} for withdrawal {} could not be queued: {}", type, withdrawalId, e.toString());
        }
    }

    // ---- sending

    private record Due(UUID id, UUID userId, String payload, int attempts) { }

    /** Every 10 seconds: send the messages that are due. */
    @Scheduled(fixedDelay = 10_000, initialDelay = 40_000)
    @SuppressWarnings("unchecked")
    public void sendDue() {
        List<Due> due;
        try {
            due = tx.execute(st -> {
                List<Object[]> rows = em.createNativeQuery("SELECT id, user_id, payload, attempts FROM business_webhook_events WHERE status = 'PENDING' AND next_attempt_at <= now() "
                        + "ORDER BY next_attempt_at LIMIT 20 FOR UPDATE SKIP LOCKED").getResultList();
                List<Due> out = new ArrayList<>();
                for (Object[] r : rows) {
                    UUID id = UUID.fromString(String.valueOf(r[0]));
                    out.add(new Due(id, UUID.fromString(String.valueOf(r[1])), String.valueOf(r[2]), ((Number) r[3]).intValue()));
                    // Pushed forward now, so a second server or the next run does not send it again while this one is in flight.
                    em.createNativeQuery("UPDATE business_webhook_events SET next_attempt_at = now() + interval '2 minutes' WHERE id = :i").setParameter("i", id).executeUpdate();
                }
                return out;
            });
        } catch (RuntimeException e) {
            log.warn("Webhook queue could not be read: {}", e.toString());
            return;
        }
        if (due == null) return;
        for (Due d : due) {
            try {
                deliver(d);
            } catch (RuntimeException e) {
                log.warn("Webhook {} failed unexpectedly: {}", d.id(), e.toString());
            }
        }
    }

    @SuppressWarnings("unchecked")
    private void deliver(Due d) {
        List<Object[]> a = em.createNativeQuery("SELECT webhook_url, webhook_secret FROM business_accounts WHERE user_id = :u").setParameter("u", d.userId()).getResultList();
        if (a.isEmpty() || a.get(0)[0] == null || a.get(0)[1] == null) {
            finish(d, false, null, "No webhook address is set.", true);
            return;
        }
        String url = String.valueOf(a.get(0)[0]), secret = String.valueOf(a.get(0)[1]);
        Integer code = null;
        String err = null;
        try {
            checkUrl(url);
            long t = System.currentTimeMillis() / 1000L;
            HttpRequest req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(8))
                    .header("Content-Type", "application/json").header("User-Agent", "DeenWallet-Webhooks/1.0")
                    .header("DeenWallet-Event-Id", d.id().toString())
                    .header("DeenWallet-Signature", "t=" + t + ",v1=" + sign(secret, t + "." + d.payload()))
                    .POST(HttpRequest.BodyPublishers.ofString(d.payload(), StandardCharsets.UTF_8)).build();
            HttpResponse<Void> res = http.send(req, HttpResponse.BodyHandlers.discarding());
            code = res.statusCode();
            if (code >= 200 && code < 300) {
                finish(d, true, code, null, false);
                return;
            }
            err = "The address answered " + code + ".";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            err = "Interrupted.";
        } catch (Exception e) {
            err = e instanceof IllegalArgumentException ? e.getMessage() : "Could not reach the address.";
        }
        finish(d, false, code, err, false);
    }

    private void finish(Due d, boolean ok, Integer code, String err, boolean giveUp) {
        final int attempts = d.attempts() + 1;
        tx.executeWithoutResult(st -> {
            if (ok) {
                em.createNativeQuery("UPDATE business_webhook_events SET status = 'DELIVERED', attempts = :a, last_status = :c, last_error = NULL, delivered_at = now() WHERE id = :i")
                        .setParameter("a", attempts).setParameter("c", code).setParameter("i", d.id()).executeUpdate();
            } else if (giveUp || attempts >= MAX_ATTEMPTS) {
                em.createNativeQuery("UPDATE business_webhook_events SET status = 'FAILED', attempts = :a, last_status = :c, last_error = :e WHERE id = :i")
                        .setParameter("a", attempts).setParameter("c", code).setParameter("e", trim(err)).setParameter("i", d.id()).executeUpdate();
            } else {
                em.createNativeQuery("UPDATE business_webhook_events SET attempts = :a, last_status = :c, last_error = :e, next_attempt_at = now() + (CAST(:m AS integer) * interval '1 minute') WHERE id = :i")
                        .setParameter("a", attempts).setParameter("c", code).setParameter("e", trim(err)).setParameter("m", BACKOFF_MIN[attempts - 1]).setParameter("i", d.id()).executeUpdate();
            }
        });
    }

    private static String trim(String s) {
        return s == null ? null : s.length() > 200 ? s.substring(0, 200) : s;
    }

    static String sign(String secret, String text) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(text.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String newSecret() {
        byte[] b = new byte[32];
        RANDOM.nextBytes(b);
        return "whsec_" + HexFormat.of().formatHex(b);
    }

    /** https only, no address with a login in it, and the name must not lead to this server's own network (checked again at every send). */
    private static void checkUrl(String url) {
        URI u;
        try {
            u = URI.create(url);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("That webhook address is not valid.");
        }
        if (url.length() > 300 || u.getHost() == null || !"https".equalsIgnoreCase(u.getScheme()) || u.getUserInfo() != null) {
            throw new IllegalArgumentException("The webhook address must be a full https:// address, for example https://example.com/deenwallet-webhook.");
        }
        try {
            for (InetAddress a : InetAddress.getAllByName(u.getHost())) {
                if (a.isAnyLocalAddress() || a.isLoopbackAddress() || a.isLinkLocalAddress() || a.isSiteLocalAddress() || a.isMulticastAddress()
                        || (a.getAddress().length == 4 && (a.getAddress()[0] & 0xFF) == 100 && (a.getAddress()[1] & 0xC0) == 64)
                        || (a.getAddress().length == 16 && (a.getAddress()[0] & 0xFE) == 0xFC)) {
                    throw new IllegalArgumentException("That webhook address points to a private network. Use your public https address.");
                }
            }
        } catch (java.net.UnknownHostException e) {
            throw new IllegalArgumentException("We could not find that webhook address. Check the spelling.");
        }
    }

    private void requireApproved(UUID userId) {
        @SuppressWarnings("unchecked")
        List<Object> st = em.createNativeQuery("SELECT status FROM business_accounts WHERE user_id = :u").setParameter("u", userId).getResultList();
        if (st.isEmpty() || !"APPROVED".equals(String.valueOf(st.get(0)))) throw new IllegalStateException("Your Developer account is not active.");
    }
}
