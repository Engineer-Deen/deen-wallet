package com.glr.deenwallet.admin;

import com.glr.deenwallet.user.User;
import com.glr.deenwallet.user.UserRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Read-only Transaction History for admins (/api/admin/transactions/history). A super admin switches it on for each admin
 * in Admin management. It only ever shows customers' transactions (never staff or agents) and cannot change anything.
 */
@RestController
@RequestMapping("/api/admin/transactions")
public class AdminTransactionHistoryController {

    private static final int PAGE = 25;

    @PersistenceContext
    private EntityManager em;

    private final UserRepository users;

    public AdminTransactionHistoryController(UserRepository users) {
        this.users = users;
    }

    @GetMapping("/history")
    @Transactional(readOnly = true)
    @SuppressWarnings("unchecked")
    public ResponseEntity<?> history(@RequestParam(defaultValue = "") String q,
                                     @RequestParam(defaultValue = "ALL") String status,
                                     @RequestParam(defaultValue = "ALL") String type,
                                     @RequestParam(defaultValue = "0") int days,
                                     @RequestParam(defaultValue = "0") int page) {
        staff();
        String st = status.trim().toUpperCase(Locale.ROOT);
        String ty = type.trim().toUpperCase(Locale.ROOT);
        String needle = q == null ? "" : q.trim().toLowerCase(Locale.ROOT);
        String digits = needle.replaceAll("\\D", "").replaceFirst("^0+", "");
        boolean search = !needle.isEmpty();
        boolean phoneSearch = digits.length() >= 5;
        String like = "%" + needle.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
        int d = Math.max(0, Math.min(days, 3650));

        String cols = "id, user_id, transaction_code, status, service_type, amount_currency, amount_value, fee_value, total_charged_value, "
                + "source_provider_id, source_phone, destination_provider_id, destination_phone, destination_holder_name, "
                + "destination_bank_name, destination_bank_account_number, destination_bank_holder_name, monime_payment_code_id, monime_payout_id, failure_reason, created_at, updated_at";
        String live = "SELECT " + cols + ", paid_in_at, payout_failed_at, refund_attempt, payer_name, false AS archived FROM transactions";
        String old = "SELECT " + cols + ", CAST(NULL AS timestamptz), CAST(NULL AS timestamptz), 0, CAST(NULL AS varchar), true FROM transactions_archive";

        StringBuilder sql = new StringBuilder("SELECT CAST(t.id AS text), t.transaction_code, t.status, t.service_type, t.amount_currency, t.amount_value, t.fee_value, t.total_charged_value, "
                + "t.source_provider_id, t.source_phone, t.destination_provider_id, t.destination_phone, t.destination_holder_name, "
                + "t.destination_bank_name, t.destination_bank_account_number, t.destination_bank_holder_name, t.monime_payment_code_id, t.monime_payout_id, t.failure_reason, t.created_at, t.updated_at, "
                + "t.paid_in_at, t.payout_failed_at, t.refund_attempt, t.payer_name, t.archived, u.full_name, u.email, u.phone, u.account_number "
                + "FROM (" + live + " UNION ALL " + old + ") t JOIN users u ON u.id = t.user_id WHERE COALESCE(u.role, 'USER') = 'USER'");
        switch (st) {
            case "COMPLETED" -> sql.append(" AND t.status = 'COMPLETED'");
            case "PENDING" -> sql.append(" AND t.status IN ('AWAITING_PAYMENT','PAID_IN','PAYING_OUT')");
            case "FAILED" -> sql.append(" AND t.status IN ('FAILED','CANCELED','PAYOUT_FAILED')");
            case "REFUND" -> sql.append(" AND t.status IN ('REFUND_PENDING','REFUNDED','NEEDS_REVIEW')");
            default -> { }
        }
        boolean typed = List.of("MOBILE_MONEY", "BANK_TRANSFER", "WAEC_RESULT_PIN", "WALLET_RECEIVE").contains(ty);
        if (typed) sql.append(" AND t.service_type = :ty");
        if (d > 0) sql.append(" AND t.created_at >= now() - (CAST(:days AS integer) * interval '1 day')");
        if (search) {
            sql.append(" AND (lower(t.transaction_code) LIKE :q ESCAPE '\\' OR lower(u.full_name) LIKE :q ESCAPE '\\' OR lower(u.email) LIKE :q ESCAPE '\\' "
                    + "OR lower(u.account_number) LIKE :q ESCAPE '\\' OR lower(t.destination_holder_name) LIKE :q ESCAPE '\\' OR lower(t.payer_name) LIKE :q ESCAPE '\\' "
                    + "OR lower(t.destination_bank_holder_name) LIKE :q ESCAPE '\\' OR t.destination_bank_account_number LIKE :q ESCAPE '\\' "
                    + "OR t.monime_payment_code_id = :exact OR t.monime_payout_id = :exact");
            if (phoneSearch) {
                sql.append(" OR regexp_replace(COALESCE(t.source_phone,''), '\\D', '', 'g') LIKE :dg OR regexp_replace(COALESCE(t.destination_phone,''), '\\D', '', 'g') LIKE :dg "
                        + "OR regexp_replace(COALESCE(u.phone,''), '\\D', '', 'g') LIKE :dg");
            }
            sql.append(")");
        }
        sql.append(" ORDER BY t.created_at DESC, t.id DESC LIMIT :lim OFFSET :off");
        jakarta.persistence.Query query = em.createNativeQuery(sql.toString());
        if (typed) query.setParameter("ty", ty);
        if (d > 0) query.setParameter("days", d);
        if (search) {
            query.setParameter("q", like).setParameter("exact", q.trim());
            if (phoneSearch) query.setParameter("dg", "%" + digits + "%");
        }
        int p = Math.max(0, page);
        query.setParameter("lim", PAGE + 1).setParameter("off", p * PAGE);
        List<Object[]> rows = query.getResultList();

        List<Map<String, Object>> items = new ArrayList<>();
        for (int i = 0; i < rows.size() && i < PAGE; i++) {
            Object[] r = rows.get(i);
            String status0 = String.valueOf(r[2]);
            String type0 = String.valueOf(r[3]);
            boolean paidIn = r[21] != null;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r[0]);
            m.put("code", r[1]);
            m.put("status", status0);
            m.put("type", type0);
            m.put("currency", r[4]);
            m.put("amount", money(r[5]));
            m.put("fee", money(r[6]));
            m.put("total", money(r[7]));
            m.put("sourceProvider", r[8]);
            m.put("sourcePhone", r[9]);
            m.put("destProvider", r[10]);
            m.put("destPhone", r[11]);
            m.put("destHolder", r[12]);
            m.put("bankName", r[13]);
            m.put("bankAccount", r[14]);
            m.put("bankHolder", r[15]);
            m.put("paymentCodeId", r[16]);
            m.put("payoutId", r[17]);
            m.put("failureReason", r[18]);
            m.put("createdAt", iso(r[19]));
            m.put("updatedAt", iso(r[20]));
            m.put("paidInAt", iso(r[21]));
            m.put("payoutFailedAt", iso(r[22]));
            m.put("refundAttempts", r[23] == null ? 0 : ((Number) r[23]).intValue());
            m.put("payerName", r[24]);
            m.put("archived", Boolean.TRUE.equals(r[25]));
            m.put("customerName", r[26]);
            m.put("customerEmail", r[27]);
            m.put("customerPhone", r[28]);
            m.put("customerAccount", r[29]);
            m.put("paymentState", paymentState(status0, paidIn));
            m.put("payoutState", payoutState(status0, type0, paidIn));
            items.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("hasMore", rows.size() > PAGE);
        return ResponseEntity.ok(out);
    }

    private static String paymentState(String status, boolean paidIn) {
        if ("AWAITING_PAYMENT".equals(status)) return "Waiting for the customer to pay";
        if ("CANCELED".equals(status) && !paidIn) return "Not paid";
        if ("FAILED".equals(status) && !paidIn) return "Not paid";
        return "Received";
    }

    private static String payoutState(String status, String type, boolean paidIn) {
        if ("WALLET_RECEIVE".equals(type)) return "Credited to the wallet";
        return switch (status) {
            case "COMPLETED" -> "WAEC_RESULT_PIN".equals(type) ? "Pin delivered" : "Paid out";
            case "PAYING_OUT" -> "Paying out now";
            case "PAYOUT_FAILED" -> "Payout failed - waiting for admin";
            case "REFUND_PENDING" -> "Refund being sent";
            case "REFUNDED" -> "Refunded to the customer";
            case "NEEDS_REVIEW" -> "Refund needs manual handling";
            case "PAID_IN" -> "Payment received, payout not started";
            default -> "No payout";
        };
    }

    private static BigDecimal money(Object o) {
        if (o == null) return BigDecimal.ZERO.setScale(2);
        return BigDecimal.valueOf(((Number) o).longValue(), 2);
    }

    private static String iso(Object o) {
        if (o == null) return null;
        if (o instanceof Timestamp ts) return ts.toInstant().toString();
        if (o instanceof java.time.Instant i) return i.toString();
        if (o instanceof java.time.OffsetDateTime odt) return odt.toInstant().toString();
        return String.valueOf(o);
    }

    private User staff() {
        Authentication a = SecurityContextHolder.getContext().getAuthentication();
        if (a == null || !a.isAuthenticated()) throw new SecurityException("Not authenticated");
        User u = users.findById(UUID.fromString((String) a.getPrincipal())).orElseThrow(() -> new SecurityException("User not found"));
        boolean admin = "SUPER_ADMIN".equals(u.getRole()) || "ADMIN".equals(u.getRole());
        if (!admin || !u.isActive()) throw new SecurityException("Transaction History is only available to admins.");
        if ("ADMIN".equals(u.getRole()) && AdminSections.parse(u.getDeniedSections()).contains("transactions")) {
            throw new SecurityException("You do not have access to Transaction History. Ask the super admin to give you access.");
        }
        return u;
    }
}
