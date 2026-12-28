package com.glr.deenwallet.agent;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * A business can limit its API keys to a list of IP addresses (single addresses, or ranges such as 203.0.113.0/24). While the list is empty every
 * address is accepted; once it has an entry, a request from any address not on the list is refused with 403 ip_not_allowed, even with a valid key.
 */
@Service
public class BusinessIpBlockService {

    private static final int MAX_BLOCKS = 50;
    private static final long CACHE_MS = 10_000L;
    private static final Pattern V4 = Pattern.compile("^\\d{1,3}(\\.\\d{1,3}){3}(/\\d{1,2})?$");
    private static final Pattern V6 = Pattern.compile("^[0-9A-Fa-f:.]{2,45}(/\\d{1,3})?$");

    private record Block(byte[] addr, int bits) { }

    private record Cached(long at, List<Block> blocks) { }

    @PersistenceContext
    private EntityManager em;

    private final TransactionTemplate tx;
    private final ConcurrentHashMap<UUID, Cached> cache = new ConcurrentHashMap<>();

    public BusinessIpBlockService(TransactionTemplate tx) {
        this.tx = tx;
    }

    private static Block parse(String text) {
        String s = text == null ? "" : text.trim();
        boolean v4 = V4.matcher(s).matches();
        if (!v4 && !(s.indexOf(':') >= 0 && V6.matcher(s).matches())) throw new IllegalArgumentException("Enter a valid IP address, or a range such as 203.0.113.0/24.");
        String host = s;
        Integer prefix = null;
        int slash = s.indexOf('/');
        if (slash >= 0) {
            host = s.substring(0, slash);
            prefix = Integer.parseInt(s.substring(slash + 1));
        }
        byte[] a;
        try {
            a = InetAddress.getByName(host).getAddress();   // a literal address: no name lookup happens
        } catch (Exception e) {
            throw new IllegalArgumentException("Enter a valid IP address, or a range such as 203.0.113.0/24.");
        }
        int max = a.length * 8;
        int bits = prefix == null ? max : prefix;
        int min = a.length == 4 ? 8 : 16;
        if (bits > max) throw new IllegalArgumentException("That range is not valid.");
        if (bits < min) throw new IllegalArgumentException("That range is too wide. Use /" + min + " or smaller ranges.");
        return new Block(a, bits);
    }

    private static String text(Block b) {
        try {
            String host = InetAddress.getByAddress(b.addr()).getHostAddress();
            return b.bits() == b.addr().length * 8 ? host : host + "/" + b.bits();
        } catch (Exception e) {
            return "";
        }
    }

    private static boolean matches(Block b, byte[] ip) {
        if (ip.length != b.addr().length) return false;
        int full = b.bits() / 8, rest = b.bits() % 8;
        for (int i = 0; i < full; i++) if (ip[i] != b.addr()[i]) return false;
        if (rest == 0) return true;
        int mask = (0xFF << (8 - rest)) & 0xFF;
        return (ip[full] & mask) == (b.addr()[full] & mask);
    }

    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> list(UUID userId) {
        List<Object[]> rows = em.createNativeQuery("SELECT CAST(id AS varchar), cidr, note, created_at FROM business_ip_blocks WHERE user_id = :u ORDER BY created_at DESC")
                .setParameter("u", userId).getResultList();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object[] r : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r[0]);
            m.put("ip", r[1]);
            m.put("note", r[2] == null ? "" : r[2]);
            m.put("createdAt", r[3] == null ? null : String.valueOf(r[3]));
            out.add(m);
        }
        return out;
    }

    public Map<String, Object> add(UUID userId, String ip, String note) {
        Block b = parse(ip);
        String cidr = text(b);
        String n = note == null ? "" : note.replaceAll("[\\p{Cntrl}<>]", " ").trim();
        if (n.length() > 60) n = n.substring(0, 60);
        final String noteText = n;
        tx.executeWithoutResult(st -> {
            Number active = (Number) em.createNativeQuery("SELECT COUNT(*) FROM business_accounts WHERE user_id = :u AND status = 'APPROVED'").setParameter("u", userId).getSingleResult();
            if (active.longValue() == 0) throw new IllegalStateException("Your Developer account is not active.");
            Number have = (Number) em.createNativeQuery("SELECT COUNT(*) FROM business_ip_blocks WHERE user_id = :u").setParameter("u", userId).getSingleResult();
            if (have.longValue() >= MAX_BLOCKS) throw new IllegalStateException("You can add up to " + MAX_BLOCKS + " addresses. Remove one first.");
            Number dup = (Number) em.createNativeQuery("SELECT COUNT(*) FROM business_ip_blocks WHERE user_id = :u AND cidr = :c").setParameter("u", userId).setParameter("c", cidr).getSingleResult();
            if (dup.longValue() > 0) throw new IllegalArgumentException("That address is already in the list.");
            em.createNativeQuery("INSERT INTO business_ip_blocks (id, user_id, cidr, note) VALUES (:id, :u, :c, :n)")
                    .setParameter("id", UUID.randomUUID()).setParameter("u", userId).setParameter("c", cidr).setParameter("n", noteText.isEmpty() ? null : noteText).executeUpdate();
        });
        cache.remove(userId);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ip", cidr);
        return m;
    }

    public void remove(UUID userId, UUID id) {
        tx.executeWithoutResult(st -> em.createNativeQuery("DELETE FROM business_ip_blocks WHERE id = :i AND user_id = :u").setParameter("i", id).setParameter("u", userId).executeUpdate());
        cache.remove(userId);
    }

    @SuppressWarnings("unchecked")
    public boolean isRefused(UUID userId, String clientIp) {
        Cached c = cache.get(userId);
        long now = System.currentTimeMillis();
        if (c == null || now - c.at() > CACHE_MS) {
            List<Object> rows = em.createNativeQuery("SELECT cidr FROM business_ip_blocks WHERE user_id = :u").setParameter("u", userId).getResultList();
            List<Block> blocks = new ArrayList<>();
            for (Object o : rows) {
                try { blocks.add(parse(String.valueOf(o))); } catch (RuntimeException ignored) { }
            }
            c = new Cached(now, blocks);
            cache.put(userId, c);
        }
        if (c.blocks().isEmpty()) return false;   // no list: every address is allowed
        if (clientIp == null || clientIp.isBlank()) return true;
        String s = clientIp.trim();
        int zone = s.indexOf('%');
        if (zone > 0) s = s.substring(0, zone);
        if (!(V4.matcher(s).matches() || (s.indexOf(':') >= 0 && V6.matcher(s).matches()))) return true;
        byte[] ip;
        try { ip = InetAddress.getByName(s).getAddress(); } catch (Exception e) { return true; }
        for (Block b : c.blocks()) if (matches(b, ip)) return false;
        return true;
    }
}
