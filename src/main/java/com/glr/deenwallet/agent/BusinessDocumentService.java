package com.glr.deenwallet.agent;

import com.glr.deenwallet.kyc.KycCrypto;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Business certificates and other business papers an agent adds to the Developer application: PDF or photo, at most 5 files, at most 2 MB each.
 * The kind of file is read from the bytes (not from what the app says) and every file is stored encrypted, like the ID photos.
 */
@Service
public class BusinessDocumentService {

    public static final int MAX_FILES = 5;
    public static final int MAX_BYTES = 2_000_000;

    @PersistenceContext
    private EntityManager em;

    private final TransactionTemplate tx;
    private final KycCrypto crypto;

    public BusinessDocumentService(TransactionTemplate tx, KycCrypto crypto) {
        this.tx = tx;
        this.crypto = crypto;
    }

    private static String iso(Object o) {
        if (o == null) return null;
        if (o instanceof Timestamp ts) return ts.toInstant().toString();
        if (o instanceof java.time.Instant i) return i.toString();
        if (o instanceof java.time.OffsetDateTime odt) return odt.toInstant().toString();
        return String.valueOf(o);
    }

    private static String contentTypeOf(byte[] b) {
        if (b.length > 5 && b[0] == '%' && b[1] == 'P' && b[2] == 'D' && b[3] == 'F' && b[4] == '-') return "application/pdf";
        if (b.length > 3 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8 && (b[2] & 0xFF) == 0xFF) return "image/jpeg";
        if (b.length > 8 && (b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G') return "image/png";
        if (b.length > 12 && b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F' && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P') return "image/webp";
        return null;
    }

    private static String cleanName(String raw, String contentType) {
        String n = raw == null ? "" : raw.replaceAll("[\\p{Cntrl}\\\\/]", " ").replaceAll("\\s+", " ").trim();
        if (n.length() > 100) n = n.substring(n.length() - 100).trim();
        if (n.isEmpty()) n = "document";
        String ext = switch (contentType) { case "application/pdf" -> ".pdf"; case "image/png" -> ".png"; case "image/webp" -> ".webp"; default -> ".jpg"; };
        int dot = n.lastIndexOf('.');
        if (dot > 0 && dot >= n.length() - 6) n = n.substring(0, dot);
        return n + ext;
    }

    @SuppressWarnings("unchecked")
    private void requireAgent(UUID userId) {
        List<Object> st = em.createNativeQuery("SELECT status FROM agent_profiles WHERE user_id = :u").setParameter("u", userId).getResultList();
        if (st.isEmpty() || !"APPROVED".equals(String.valueOf(st.get(0)))) throw new IllegalStateException("Your agent account is not approved.");
    }

    /** The agent's own documents (no file contents). */
    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> list(UUID userId) {
        List<Object[]> rows = em.createNativeQuery("SELECT id, name, content_type, size_bytes, created_at FROM business_documents WHERE user_id = :u ORDER BY created_at, name")
                .setParameter("u", userId).getResultList();
        return meta(rows);
    }

    static List<Map<String, Object>> meta(List<Object[]> rows) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object[] r : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", String.valueOf(r[0]));
            m.put("name", r[1]);
            m.put("contentType", r[2]);
            m.put("sizeBytes", ((Number) r[3]).longValue());
            m.put("createdAt", iso(r[4]));
            out.add(m);
        }
        return out;
    }

    /** Adds one file (base64, a data: address is accepted too). */
    public List<Map<String, Object>> add(UUID userId, String name, String data) {
        requireAgent(userId);
        String b64 = data == null ? "" : data.trim();
        int comma = b64.indexOf(',');
        if (b64.startsWith("data:") && comma > 0) b64 = b64.substring(comma + 1);
        if (b64.isEmpty()) throw new IllegalArgumentException("Choose a file first.");
        if (b64.length() > MAX_BYTES / 3 * 4 + 16) throw new IllegalArgumentException("That file is too large. Each file can be at most 2 MB.");
        byte[] plain;
        try { plain = Base64.getDecoder().decode(b64.replaceAll("\\s", "")); }
        catch (IllegalArgumentException e) { throw new IllegalArgumentException("That file could not be read. Try another."); }
        if (plain.length == 0 || plain.length > MAX_BYTES) throw new IllegalArgumentException("That file is too large. Each file can be at most 2 MB.");
        String type = contentTypeOf(plain);
        if (type == null) throw new IllegalArgumentException("Only PDF files and photos (JPEG, PNG or WebP) are allowed.");
        final String fileName = cleanName(name, type);
        final UUID id = UUID.randomUUID();
        final byte[] sealed = crypto.encrypt(plain, "business-doc:" + userId + ":" + id);
        final byte[] copy = plain;
        tx.executeWithoutResult(st -> {
            // Locking the agent row makes two uploads at the same moment count one after the other against the limit of 5.
            em.createNativeQuery("SELECT user_id FROM agent_profiles WHERE user_id = :u FOR UPDATE").setParameter("u", userId).getResultList();
            long have = ((Number) em.createNativeQuery("SELECT COUNT(*) FROM business_documents WHERE user_id = :u").setParameter("u", userId).getSingleResult()).longValue();
            if (have >= MAX_FILES) throw new IllegalArgumentException("You can add up to " + MAX_FILES + " files. Remove one to add another.");
            em.createNativeQuery("INSERT INTO business_documents (id, user_id, name, content_type, size_bytes, data) VALUES (:id, :u, :n, :ct, :sz, :d)")
                    .setParameter("id", id).setParameter("u", userId).setParameter("n", fileName).setParameter("ct", type)
                    .setParameter("sz", copy.length).setParameter("d", sealed).executeUpdate();
        });
        return list(userId);
    }

    /** Removes one of the agent's own files, only while the Developer account is not yet approved (an approved account keeps its papers on record). */
    public List<Map<String, Object>> remove(UUID userId, UUID docId) {
        tx.executeWithoutResult(st -> {
            List<?> b = em.createNativeQuery("SELECT status FROM business_accounts WHERE user_id = :u").setParameter("u", userId).getResultList();
            String status = b.isEmpty() ? "NONE" : String.valueOf(b.get(0));
            if ("APPROVED".equals(status) || "SUSPENDED".equals(status)) {
                throw new IllegalStateException("Your Developer account is approved, so these papers stay on record. Contact support to change them.");
            }
            em.createNativeQuery("DELETE FROM business_documents WHERE id = :i AND user_id = :u").setParameter("i", docId).setParameter("u", userId).executeUpdate();
        });
        return list(userId);
    }

    /** One file, decrypted, as base64. With ownerId set it must belong to that agent. */
    @SuppressWarnings("unchecked")
    public Map<String, String> file(UUID ownerId, UUID docId) {
        jakarta.persistence.Query q = em.createNativeQuery("SELECT user_id, name, content_type, data FROM business_documents WHERE id = :i" + (ownerId == null ? "" : " AND user_id = :u"))
                .setParameter("i", docId);
        if (ownerId != null) q.setParameter("u", ownerId);
        List<Object[]> rows = q.getResultList();
        if (rows.isEmpty()) throw new IllegalArgumentException("That file was not found.");
        UUID owner = UUID.fromString(String.valueOf(rows.get(0)[0]));
        byte[] plain = crypto.decrypt((byte[]) rows.get(0)[3], "business-doc:" + owner + ":" + docId);
        Map<String, String> out = new LinkedHashMap<>();
        out.put("name", String.valueOf(rows.get(0)[1]));
        out.put("contentType", String.valueOf(rows.get(0)[2]));
        out.put("data", Base64.getEncoder().encodeToString(plain));
        return out;
    }
}
