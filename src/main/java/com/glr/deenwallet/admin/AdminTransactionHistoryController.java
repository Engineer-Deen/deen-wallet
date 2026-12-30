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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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

    /** What the agents did, for an admin looking into a concern (read only): wallet ledger, business deposits or business withdrawals. */
    @GetMapping("/agents")
    @Transactional(readOnly = true)
    @SuppressWarnings("unchecked")
    public ResponseEntity<?> agentActivity(@RequestParam(defaultValue = "wallet") String kind,
                                           @RequestParam(defaultValue = "") String q,
                                           @RequestParam(defaultValue = "0") int days,
                                           @RequestParam(defaultValue = "0") int page) {
        staff();
        final boolean deposits = "deposits".equalsIgnoreCase(kind), withdrawals = "withdrawals".equalsIgnoreCase(kind);
        String needle = q == null ? "" : q.trim().toLowerCase(Locale.ROOT);
        boolean search = !needle.isEmpty();
        String like = "%" + needle.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
        String digits = needle.replaceAll("\\D", "");
        boolean phoneSearch = digits.length() >= 5;
        String tail = needle.length() >= 8 ? needle.substring(needle.length() - 8).toUpperCase(Locale.ROOT) : "-";
        int d = Math.max(0, Math.min(days, 3650));
        String who = "u.full_name, p.agent_code, p.shop_name, ";
        String person = " OR lower(u.full_name) LIKE :q ESCAPE '\\' OR lower(u.email) LIKE :q ESCAPE '\\' OR lower(p.agent_code) LIKE :q ESCAPE '\\' OR lower(p.shop_name) LIKE :q ESCAPE '\\'"
                + (phoneSearch ? " OR regexp_replace(COALESCE(u.phone,''), '\\D', '', 'g') LIKE :dg" : "");
        StringBuilder sql;
        if (deposits) {
            sql = new StringBuilder("SELECT d.reference, COALESCE(d.customer_name, t.payer_name), d.amount_minor, d.fee_minor, d.net_minor, "
                    + "CASE WHEN d.status = 'PENDING' AND d.expires_at < now() THEN 'EXPIRED' ELSE d.status END, d.test, d.created_at, d.description, t.transaction_code, " + who + "d.id "
                    + "FROM business_deposits d JOIN users u ON u.id = d.user_id JOIN agent_profiles p ON p.user_id = u.id LEFT JOIN transactions t ON t.id = d.transaction_id WHERE 1 = 1");
            if (d > 0) sql.append(" AND d.created_at >= now() - (CAST(:days AS integer) * interval '1 day')");
            if (search) sql.append(" AND (lower(d.reference) LIKE :q ESCAPE '\\' OR lower(COALESCE(d.customer_name, t.payer_name, '')) LIKE :q ESCAPE '\\' OR lower(COALESCE(d.description, '')) LIKE :q ESCAPE '\\' "
                    + "OR lower(COALESCE(t.transaction_code, '')) LIKE :q ESCAPE '\\'" + person + ")");
            sql.append(" ORDER BY d.created_at DESC, d.id DESC LIMIT :lim OFFSET :off");
        } else if (withdrawals) {
            sql = new StringBuilder("SELECT w.id, w.amount_minor, w.fee_minor, w.method, w.destination, w.holder_name, w.status, w.failure_reason, w.created_at, " + who + "w.id "
                    + "FROM business_withdrawals w JOIN users u ON u.id = w.user_id JOIN agent_profiles p ON p.user_id = u.id WHERE 1 = 1");
            if (d > 0) sql.append(" AND w.created_at >= now() - (CAST(:days AS integer) * interval '1 day')");
            if (search) sql.append(" AND (lower(w.destination) LIKE :q ESCAPE '\\' OR lower(COALESCE(w.holder_name, '')) LIKE :q ESCAPE '\\' OR upper(substr(CAST(w.id AS text), 1, 8)) = :tail" + person + ")");
            sql.append(" ORDER BY w.created_at DESC, w.id DESC LIMIT :lim OFFSET :off");
        } else {
            sql = new StringBuilder("SELECT e.kind, e.amount_value, e.balance_after, e.note, e.counterparty_name, e.created_at, e.id, " + who + "e.id "
                    + "FROM wallet_entries e JOIN users u ON u.id = e.user_id JOIN agent_profiles p ON p.user_id = u.id WHERE 1 = 1");
            if (d > 0) sql.append(" AND e.created_at >= now() - (CAST(:days AS integer) * interval '1 day')");
            if (search) sql.append(" AND (lower(COALESCE(e.counterparty_name, '')) LIKE :q ESCAPE '\\' OR lower(COALESCE(e.note, '')) LIKE :q ESCAPE '\\' OR upper(substr(CAST(e.id AS text), 1, 8)) = :tail" + person + ")");
            sql.append(" ORDER BY e.created_at DESC, e.id DESC LIMIT :lim OFFSET :off");
        }
        jakarta.persistence.Query query = em.createNativeQuery(sql.toString());
        if (d > 0) query.setParameter("days", d);
        if (search) {
            query.setParameter("q", like);
            if (deposits == false) query.setParameter("tail", tail);
            if (phoneSearch) query.setParameter("dg", "%" + digits + "%");
        }
        int p0 = Math.max(0, page);
        query.setParameter("lim", PAGE + 1).setParameter("off", p0 * PAGE);
        List<Object[]> rows = query.getResultList();
        List<Map<String, Object>> items = new ArrayList<>();
        for (int i = 0; i < rows.size() && i < PAGE; i++) {
            Object[] r = rows.get(i);
            Map<String, Object> m = new LinkedHashMap<>();
            int w0;
            if (deposits) {
                w0 = 10;
                m.put("reference", r[0]);
                m.put("customer", r[1]);
                m.put("amountMinor", ((Number) r[2]).longValue());
                m.put("feeMinor", ((Number) r[3]).longValue());
                m.put("netMinor", ((Number) r[4]).longValue());
                m.put("status", String.valueOf(r[5]).toLowerCase(Locale.ROOT));
                m.put("test", Boolean.TRUE.equals(r[6]));
                m.put("at", iso(r[7]));
                m.put("description", r[8]);
                m.put("paymentReference", r[9]);
            } else if (withdrawals) {
                w0 = 9;
                m.put("reference", "BW-" + String.valueOf(r[0]).replace("-", "").substring(0, 8).toUpperCase(Locale.ROOT));
                m.put("amountMinor", ((Number) r[1]).longValue());
                m.put("feeMinor", ((Number) r[2]).longValue());
                m.put("method", r[3]);
                m.put("destination", r[4]);
                m.put("holder", r[5]);
                m.put("status", String.valueOf(r[6]).toLowerCase(Locale.ROOT));
                m.put("reason", r[7]);
                m.put("at", iso(r[8]));
            } else {
                w0 = 7;
                m.put("kind", r[0]);
                m.put("amountMinor", ((Number) r[1]).longValue());
                m.put("balanceAfterMinor", r[2] == null ? null : ((Number) r[2]).longValue());
                m.put("note", r[3]);
                m.put("counterparty", r[4]);
                m.put("at", iso(r[5]));
                m.put("receiptNo", "AG-" + (r[5] instanceof Timestamp t0 ? java.time.format.DateTimeFormatter.BASIC_ISO_DATE.withZone(java.time.ZoneOffset.UTC).format(t0.toInstant()) : "00000000")
                        + "-" + String.valueOf(r[6]).replace("-", "").substring(0, 8).toUpperCase(Locale.ROOT));
            }
            m.put("agentName", r[w0]);
            m.put("agentCode", r[w0 + 1]);
            m.put("shop", r[w0 + 2]);
            items.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("kind", deposits ? "deposits" : withdrawals ? "withdrawals" : "wallet");
        out.put("items", items);
        out.put("hasMore", rows.size() > PAGE);
        return ResponseEntity.ok(out);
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
                + "destination_bank_name, destination_bank_account_number, destination_bank_holder_name, monime_payment_code_id, monime_payout_id, failure_reason, created_at, updated_at, monime_ussd_code";
        String live = "SELECT " + cols + ", paid_in_at, payout_failed_at, refund_attempt, payer_name, false AS archived FROM transactions";
        String old = "SELECT " + cols + ", CAST(NULL AS timestamptz), CAST(NULL AS timestamptz), 0, CAST(NULL AS varchar), true FROM transactions_archive";

        StringBuilder sql = new StringBuilder("SELECT CAST(t.id AS text), t.transaction_code, t.status, t.service_type, t.amount_currency, t.amount_value, t.fee_value, t.total_charged_value, "
                + "t.source_provider_id, t.source_phone, t.destination_provider_id, t.destination_phone, t.destination_holder_name, "
                + "t.destination_bank_name, t.destination_bank_account_number, t.destination_bank_holder_name, t.monime_payment_code_id, t.monime_payout_id, t.failure_reason, t.created_at, t.updated_at, "
                + "t.paid_in_at, t.payout_failed_at, t.refund_attempt, t.payer_name, t.archived, u.full_name, u.email, u.phone, u.account_number, t.monime_ussd_code "
                + "FROM (" + live + " UNION ALL " + old + ") t JOIN users u ON u.id = t.user_id WHERE (COALESCE(u.role, 'USER') = 'USER'"
                + (search ? " OR (u.role = 'AGENT' AND upper(t.transaction_code) = :exactUp)" : "") + ")");
        switch (st) {
            case "COMPLETED" -> sql.append(" AND t.status = 'COMPLETED'");
            case "PENDING" -> sql.append(" AND t.status IN ('AWAITING_PAYMENT','PAID_IN','PAYING_OUT')");
            case "FAILED" -> sql.append(" AND t.status IN ('FAILED','CANCELED','PAYOUT_FAILED')");
            case "REFUND" -> sql.append(" AND t.status IN ('REFUND_PENDING','REFUNDED','NEEDS_REVIEW')");
            default -> { }
        }
        boolean typed = List.of("MOBILE_MONEY", "BANK_TRANSFER", "WAEC_RESULT_PIN", "WALLET_RECEIVE", "BUSINESS_DEPOSIT").contains(ty);
        if (typed) sql.append(" AND t.service_type = :ty");
        if (d > 0) sql.append(" AND t.created_at >= now() - (CAST(:days AS integer) * interval '1 day')");
        if (search) {
            sql.append(" AND (lower(t.transaction_code) LIKE :q ESCAPE '\\' OR lower(u.full_name) LIKE :q ESCAPE '\\' OR lower(u.email) LIKE :q ESCAPE '\\' "
                    + "OR lower(u.account_number) LIKE :q ESCAPE '\\' OR lower(t.destination_holder_name) LIKE :q ESCAPE '\\' OR lower(t.payer_name) LIKE :q ESCAPE '\\' "
                    + "OR lower(t.destination_bank_holder_name) LIKE :q ESCAPE '\\' OR t.destination_bank_account_number LIKE :q ESCAPE '\\' "
                    + "OR t.monime_payment_code_id = :exact OR t.monime_payout_id = :exact OR CAST(t.id AS text) = :exactLow");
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
            query.setParameter("q", like).setParameter("exact", q.trim()).setParameter("exactUp", needle.toUpperCase(Locale.ROOT)).setParameter("exactLow", needle);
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
            m.put("ussdCode", r[30]);
            m.put("paymentState", paymentState(status0, paidIn));
            m.put("payoutState", payoutState(status0, type0, paidIn));
            items.add(m);
        }
        if (search && p == 0) {
            items.addAll(0, otherIds(needle));
            items.addAll(0, new AdminIdLookup(em).find(needle));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("hasMore", rows.size() > PAGE);
        return ResponseEntity.ok(out);
    }

    private static final Pattern WL_ID = Pattern.compile("^wl-(\\d{8})-([0-9a-f]{8})$");
    private static final Pattern AX_ID = Pattern.compile("^ax-([0-9a-f]{8})$");
    private static final Pattern ANY_UUID = Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

    /** Finds wallet movements (WL-... or the old long wallet code) and agent transfers abroad (AX-...). needle is lower case. */
    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> otherIds(String needle) {
        List<Map<String, Object>> out = new ArrayList<>();
        String hex = null, full = null;
        boolean clean = false;
        Matcher wl = WL_ID.matcher(needle);
        if (wl.matches()) { hex = wl.group(2); clean = true; }
        else {
            Matcher u = ANY_UUID.matcher(needle);
            if (u.find()) { full = u.group(); hex = full.substring(0, 8); }
        }
        if (hex != null) {
            List<Object[]> rows = em.createNativeQuery("SELECT CAST(e.id AS text), e.kind, e.status, e.method, e.amount_minor, e.fee_minor, e.reference, e.created_at, e.completed_at, e.note, "
                            + "u.full_name, u.email, u.phone, u.account_number FROM customer_wallet_entries e JOIN users u ON u.id = e.user_id "
                            + "WHERE COALESCE(u.role, 'USER') IN ('USER', 'AGENT') AND (lower(e.reference) LIKE :pat OR CAST(e.id AS text) LIKE :idp) ORDER BY e.created_at DESC LIMIT 20")
                    .setParameter("pat", "%-" + hex + "-%").setParameter("idp", hex + "-%").getResultList();
            for (Object[] r : rows) {
                String id = String.valueOf(r[0]);
                String ref = r[6] == null ? "" : String.valueOf(r[6]);
                java.time.Instant created = instant(r[7]);
                String code = com.glr.deenwallet.userwallet.UserWalletService.cleanId(ref, UUID.fromString(id), created);
                boolean ok = clean ? code.equalsIgnoreCase(needle) : (ref + " " + id).toLowerCase(Locale.ROOT).contains(full);
                if (!ok) continue;
                String kind = String.valueOf(r[1]);
                String status = String.valueOf(r[2]);
                long minor = ((Number) r[4]).longValue(), fee = ((Number) r[5]).longValue();
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", id);
                m.put("code", code);
                m.put("status", "COMPLETED".equals(status) ? "COMPLETED" : "PENDING".equals(status) ? "AWAITING_PAYMENT" : "FAILED");
                m.put("type", "WALLET_" + kind);
                m.put("currency", "SLE");
                m.put("amount", money(minor));
                m.put("fee", money(fee));
                m.put("total", money(minor + fee));
                m.put("createdAt", iso(r[7]));
                m.put("customerName", r[10]);
                m.put("customerEmail", r[11]);
                m.put("customerPhone", r[12]);
                m.put("customerAccount", r[13]);
                m.put("paymentState", "");
                m.put("payoutState", walletKind(kind) + " - " + ("COMPLETED".equals(status) ? "completed" : "PENDING".equals(status) ? "waiting" : "failed"));
                m.put("simple", true);
                List<List<String>> d = new ArrayList<>();
                d.add(List.of("Type", walletKind(kind)));
                d.add(List.of("Status", "COMPLETED".equals(status) ? "Completed" : "PENDING".equals(status) ? "Waiting" : "Failed"));
                if (r[3] != null) d.add(List.of("Method", "MOMO".equals(r[3]) ? "Mobile money" : "BANK".equals(r[3]) ? "Bank" : "CARD".equals(r[3]) ? "Card" : "DEEN".equals(r[3]) ? "DeenWallet" : String.valueOf(r[3])));
                if (r[9] != null) d.add(List.of("Details", String.valueOf(r[9])));
                d.add(List.of("Started", iso(r[7])));
                if (r[8] != null) d.add(List.of("Completed", iso(r[8])));
                m.put("details", d);
                out.add(m);
            }
        }
        Matcher ax = AX_ID.matcher(needle);
        if (ax.matches()) {
            List<Object[]> rows = em.createNativeQuery("SELECT CAST(t.id AS text), t.status, t.country_name, t.dest_provider_name, t.recipient_first, t.recipient_last, t.recipient_phone, "
                            + "t.send_minor, t.dw_fee_minor, t.total_minor, t.receive_amount, t.receive_currency, t.sender_name, t.created_at, t.completed_at, u.full_name, u.email, u.phone, u.account_number "
                            + "FROM agent_abroad_transfers t JOIN users u ON u.id = t.agent_id WHERE CAST(t.id AS text) LIKE :p ORDER BY t.created_at DESC LIMIT 5")
                    .setParameter("p", ax.group(1) + "-%").getResultList();
            for (Object[] r : rows) {
                String status = String.valueOf(r[1]);
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", r[0]);
                m.put("code", "AX-" + ax.group(1).toUpperCase(Locale.ROOT));
                m.put("status", "COMPLETED".equals(status) ? "COMPLETED" : "REFUNDED".equals(status) ? "REFUNDED" : "PAYING_OUT");
                m.put("type", "AGENT_ABROAD");
                m.put("currency", "SLE");
                m.put("amount", money(r[7]));
                m.put("fee", money(r[8]));
                m.put("total", money(r[9]));
                m.put("createdAt", iso(r[13]));
                m.put("customerName", r[15] + " (agent)");
                m.put("customerEmail", r[16]);
                m.put("customerPhone", r[17]);
                m.put("customerAccount", r[18]);
                m.put("paymentState", "");
                m.put("payoutState", "COMPLETED".equals(status) ? "Delivered abroad" : "REFUNDED".equals(status) ? "Refunded to the agent" : "Being sent abroad");
                m.put("simple", true);
                List<List<String>> d = new ArrayList<>();
                d.add(List.of("Type", "Agent transfer abroad"));
                d.add(List.of("Status", "COMPLETED".equals(status) ? "Delivered" : "REFUNDED".equals(status) ? "Refunded" : "Being sent"));
                d.add(List.of("Country", String.valueOf(r[2])));
                d.add(List.of("Paid out through", String.valueOf(r[3])));
                d.add(List.of("Receiver", r[4] + " " + r[5]));
                d.add(List.of("Receiver phone", String.valueOf(r[6])));
                d.add(List.of("Receiver gets", r[10] + " " + r[11]));
                d.add(List.of("Sender (walk-in customer)", String.valueOf(r[12])));
                d.add(List.of("Started", iso(r[13])));
                if (r[14] != null) d.add(List.of("Finished", iso(r[14])));
                m.put("details", d);
                out.add(m);
            }
        }
        return out;
    }

    private static String walletKind(String kind) {
        return switch (kind) {
            case "TOPUP" -> "Wallet top-up";
            case "TRANSFER_OUT" -> "DeenWallet transfer sent";
            case "TRANSFER_IN" -> "DeenWallet transfer received";
            case "SPEND" -> "Paid from the wallet";
            case "REFUND" -> "Refund to the wallet";
            case "RECEIVE" -> "Money received into the wallet";
            default -> kind;
        };
    }

    private static java.time.Instant instant(Object o) {
        if (o instanceof Timestamp ts) return ts.toInstant();
        if (o instanceof java.time.Instant i) return i;
        if (o instanceof java.time.OffsetDateTime odt) return odt.toInstant();
        return java.time.Instant.now();
    }

    private static String paymentState(String status, boolean paidIn) {
        if ("AWAITING_PAYMENT".equals(status)) return "Waiting for the customer to pay";
        if ("CANCELED".equals(status) && !paidIn) return "Not paid";
        if ("FAILED".equals(status) && !paidIn) return "Not paid";
        return "Received";
    }

    private static String payoutState(String status, String type, boolean paidIn) {
        if ("WALLET_RECEIVE".equals(type)) return "Credited to the wallet";
        if ("BUSINESS_DEPOSIT".equals(type)) return "Credited to the business wallet";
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
