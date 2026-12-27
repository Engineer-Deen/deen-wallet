package com.glr.deenwallet.admin;

import jakarta.persistence.EntityManager;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds the transaction IDs that are not in the main transactions table, so that EVERY ID shown in the customer app and the agents
 * app can be looked up in Admin > Transactions:
 * AG-date-code (agent and admin wallet history receipts), WD-code (wallet withdrawals), XB-code (customer send abroad) and DW-code
 * (money received from abroad). Results are shaped like the other "simple" items of AdminTransactionHistoryController.
 */
final class AdminIdLookup {

    private static final Pattern AG = Pattern.compile("^ag-(\\d{8})-([0-9a-f]{8})$");
    private static final Pattern WD = Pattern.compile("^wd-([0-9a-f]{8})$");
    private static final Pattern XB = Pattern.compile("^xb-([0-9a-f]{8})$");
    private static final Pattern DW10 = Pattern.compile("^dw-([0-9a-f]{10})$");

    private final EntityManager em;

    AdminIdLookup(EntityManager em) { this.em = em; }

    /** needle is lower case and trimmed. */
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> find(String needle) {
        List<Map<String, Object>> out = new ArrayList<>();
        Matcher m;
        if ((m = AG.matcher(needle)).matches()) {
            List<Object[]> rows = em.createNativeQuery("SELECT CAST(e.id AS text), e.kind, e.amount_value, e.balance_after, e.note, e.counterparty_name, e.created_at, "
                            + "u.full_name, u.email, u.phone, u.account_number, COALESCE(u.role, 'USER'), "
                            + "(SELECT CAST(t.id AS text) FROM agent_abroad_transfers t WHERE t.agent_id = e.user_id AND t.created_at = e.created_at LIMIT 1) "
                            + "FROM wallet_entries e JOIN users u ON u.id = e.user_id "
                            + "WHERE CAST(e.id AS text) LIKE :p AND to_char(e.created_at AT TIME ZONE 'UTC', 'YYYYMMDD') = :d ORDER BY e.created_at DESC LIMIT 5")
                    .setParameter("p", m.group(2) + "-%").setParameter("d", m.group(1)).getResultList();
            for (Object[] r : rows) {
                String kind = String.valueOf(r[1]);
                Map<String, Object> it = base(r[0], "AG-" + m.group(1) + "-" + m.group(2).toUpperCase(Locale.ROOT), "COMPLETED", "AGENT_WALLET", "SLE",
                        minor(r[2]), BigDecimal.ZERO.setScale(2), minor(r[2]), r[6]);
                who(it, r[7] + ("AGENT".equals(String.valueOf(r[11])) ? " (agent)" : " (" + String.valueOf(r[11]).toLowerCase(Locale.ROOT) + ")"), r[8], r[9], r[10]);
                it.put("payoutState", kindLabel(kind));
                List<List<String>> d = new ArrayList<>();
                d.add(List.of("Type", kindLabel(kind)));
                d.add(List.of("Amount", minor(r[2]).toPlainString() + " SLE"));
                d.add(List.of("Wallet balance after", minor(r[3]).toPlainString() + " SLE"));
                if (r[5] != null) d.add(List.of("Customer", String.valueOf(r[5])));
                if (r[4] != null) d.add(List.of("Details", String.valueOf(r[4])));
                if (r[12] != null) d.add(List.of("Transfer reference", "AX-" + String.valueOf(r[12]).replace("-", "").substring(0, 8).toUpperCase(Locale.ROOT)));
                d.add(List.of("Time", String.valueOf(iso(r[6]))));
                it.put("details", d);
                out.add(it);
            }
        }
        if ((m = WD.matcher(needle)).matches()) {
            List<Object[]> rows = em.createNativeQuery("SELECT CAST(w.id AS text), w.scope, w.amount_value, w.fee_value, w.method, w.provider_id, w.destination, w.holder_name, "
                            + "w.status, w.failure_reason, w.created_at, w.completed_at, u.full_name, u.email, u.phone, u.account_number, COALESCE(u.role, 'USER') "
                            + "FROM wallet_withdrawals w JOIN users u ON u.id = w.owner_user_id WHERE CAST(w.id AS text) LIKE :p ORDER BY w.created_at DESC LIMIT 5")
                    .setParameter("p", m.group(1) + "-%").getResultList();
            for (Object[] r : rows) {
                String st = String.valueOf(r[8]);
                String status = "COMPLETED".equals(st) ? "COMPLETED" : ("PENDING".equals(st) || "REVIEW".equals(st)) ? "PAYING_OUT" : "FAILED";
                long amt = ((Number) r[2]).longValue(), fee = ((Number) r[3]).longValue();
                Map<String, Object> it = base(r[0], "WD-" + m.group(1).toUpperCase(Locale.ROOT), status, "WALLET_WITHDRAWAL", "SLE",
                        minor(amt), minor(fee), minor(amt + fee), r[10]);
                who(it, r[12] + " (" + String.valueOf(r[16]).toLowerCase(Locale.ROOT) + ")", r[13], r[14], r[15]);
                it.put("payoutState", "Wallet withdrawal - " + st.toLowerCase(Locale.ROOT));
                List<List<String>> d = new ArrayList<>();
                d.add(List.of("Type", "Wallet withdrawal (" + r[1] + ")"));
                d.add(List.of("Status", st));
                d.add(List.of("Method", "momo".equalsIgnoreCase(String.valueOf(r[4])) ? "Mobile money" : "Bank"));
                d.add(List.of("Paid out through", String.valueOf(r[5])));
                d.add(List.of("Destination", String.valueOf(r[6]) + (r[7] == null ? "" : " - " + r[7])));
                if (r[9] != null) d.add(List.of("Failure", String.valueOf(r[9])));
                d.add(List.of("Started", String.valueOf(iso(r[10]))));
                if (r[11] != null) d.add(List.of("Completed", String.valueOf(iso(r[11]))));
                it.put("details", d);
                out.add(it);
            }
        }
        if ((m = XB.matcher(needle)).matches()) {
            List<Object[]> rows = em.createNativeQuery("SELECT CAST(t.id AS text), t.status, t.send_amount, t.send_currency, t.fee_amount, t.receive_amount, t.receive_currency, "
                            + "t.payer_phone, t.dest_country, t.dest_provider, t.recipient_phone, t.recipient_first_name, t.recipient_last_name, t.failure_message, t.created_at, t.completed_at, "
                            + "u.full_name, u.email, u.phone, u.account_number FROM cross_border_transfers t JOIN users u ON u.id = t.user_id "
                            + "WHERE CAST(t.id AS text) LIKE :p ORDER BY t.created_at DESC LIMIT 5")
                    .setParameter("p", m.group(1) + "-%").getResultList();
            for (Object[] r : rows) {
                String st = String.valueOf(r[1]);
                String status = "COMPLETED".equals(st) ? "COMPLETED" : st.startsWith("REFUND") ? "REFUNDED" : (st.startsWith("FAIL") || st.startsWith("CANCEL")) ? "FAILED" : "PAYING_OUT";
                BigDecimal send = (BigDecimal) r[2], fee = (BigDecimal) r[4];
                Map<String, Object> it = base(r[0], "XB-" + m.group(1).toUpperCase(Locale.ROOT), status, "CROSS_BORDER", String.valueOf(r[3]),
                        send, fee, send.add(fee), r[14]);
                who(it, r[16], r[17], r[18], r[19]);
                it.put("payoutState", "Send abroad - " + st.toLowerCase(Locale.ROOT));
                List<List<String>> d = new ArrayList<>();
                d.add(List.of("Type", "Customer send abroad"));
                d.add(List.of("Status", st));
                d.add(List.of("Paid by (customer mobile money)", String.valueOf(r[7])));
                d.add(List.of("Country", String.valueOf(r[8])));
                d.add(List.of("Paid out through", String.valueOf(r[9])));
                d.add(List.of("Receiver", r[11] + " " + r[12]));
                d.add(List.of("Receiver phone", String.valueOf(r[10])));
                d.add(List.of("Receiver gets", ((BigDecimal) r[5]).stripTrailingZeros().toPlainString() + " " + r[6]));
                if (r[13] != null) d.add(List.of("Failure", String.valueOf(r[13])));
                d.add(List.of("Started", String.valueOf(iso(r[14]))));
                if (r[15] != null) d.add(List.of("Finished", String.valueOf(iso(r[15]))));
                it.put("details", d);
                out.add(it);
            }
        }
        if ((m = DW10.matcher(needle)).matches()) {
            List<Object[]> rows = em.createNativeQuery("SELECT CAST(a.id AS text), a.status, a.send_amount, a.send_currency, a.receive_minor, a.country, a.provider, a.payer_phone, "
                            + "a.sender_name, a.failure_message, a.created_at, a.completed_at, u.full_name, u.email, u.phone, u.account_number "
                            + "FROM abroad_payments a JOIN users u ON u.id = a.user_id WHERE replace(CAST(a.id AS text), '-', '') LIKE :p ORDER BY a.created_at DESC LIMIT 5")
                    .setParameter("p", m.group(1) + "%").getResultList();
            for (Object[] r : rows) {
                String st = String.valueOf(r[1]);
                String status = "COMPLETED".equals(st) ? "COMPLETED" : "PENDING".equals(st) ? "AWAITING_PAYMENT" : "REVIEW".equals(st) ? "NEEDS_REVIEW" : "FAILED";
                BigDecimal send = (BigDecimal) r[2];
                Map<String, Object> it = base(r[0], "DW-" + m.group(1).toUpperCase(Locale.ROOT), status, "ABROAD_RECEIVE", String.valueOf(r[3]),
                        send, BigDecimal.ZERO.setScale(2), send, r[10]);
                who(it, r[12], r[13], r[14], r[15]);
                it.put("payoutState", "Received from abroad - " + st.toLowerCase(Locale.ROOT));
                List<List<String>> d = new ArrayList<>();
                d.add(List.of("Type", "Money received from abroad"));
                d.add(List.of("Status", st));
                d.add(List.of("Sender", String.valueOf(r[8])));
                d.add(List.of("Sender phone", String.valueOf(r[7])));
                d.add(List.of("Country", String.valueOf(r[5])));
                d.add(List.of("Paid through", String.valueOf(r[6])));
                d.add(List.of("Sent", send.toPlainString() + " " + r[3]));
                d.add(List.of("Customer is credited", minor(r[4]).toPlainString() + " SLE"));
                if (r[9] != null) d.add(List.of("Failure", String.valueOf(r[9])));
                d.add(List.of("Started", String.valueOf(iso(r[10]))));
                if (r[11] != null) d.add(List.of("Completed", String.valueOf(iso(r[11]))));
                it.put("details", d);
                out.add(it);
            }
        }
        return out;
    }

    private static Map<String, Object> base(Object id, String code, String status, String type, String currency, BigDecimal amount, BigDecimal fee, BigDecimal total, Object created) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("code", code);
        m.put("status", status);
        m.put("type", type);
        m.put("currency", currency);
        m.put("amount", amount);
        m.put("fee", fee);
        m.put("total", total);
        m.put("createdAt", iso(created));
        m.put("paymentState", "");
        m.put("simple", true);
        return m;
    }

    private static void who(Map<String, Object> m, Object name, Object email, Object phone, Object account) {
        m.put("customerName", name);
        m.put("customerEmail", email);
        m.put("customerPhone", phone);
        m.put("customerAccount", account);
    }

    private static void who(Map<String, Object> m, Object name, Object email, Object phone) { who(m, name, email, phone, null); }

    private static BigDecimal minor(Object o) { return BigDecimal.valueOf(((Number) o).longValue(), 2); }

    private static String iso(Object o) {
        if (o == null) return null;
        if (o instanceof Timestamp ts) return ts.toInstant().toString();
        if (o instanceof java.time.Instant i) return i.toString();
        if (o instanceof java.time.OffsetDateTime odt) return odt.toInstant().toString();
        return String.valueOf(o);
    }

    private static String kindLabel(String kind) {
        return switch (kind) {
            case "CASHOUT_PAID" -> "Cash out paid";
            case "CASHOUT_COMMISSION", "CASHIN_COMMISSION", "WAEC_COMMISSION", "ABROAD_COMMISSION" -> "Commission";
            case "WITHDRAWAL" -> "Withdrawal";
            case "WITHDRAWAL_REVERSAL" -> "Withdrawal returned";
            case "CASHIN" -> "Cash in";
            case "CASHIN_REVERSAL" -> "Cash in returned";
            case "TRANSFER_IN" -> "Float added";
            case "WAEC_SALE" -> "WAEC pins sold";
            case "ABROAD_SEND" -> "Sent abroad";
            case "ABROAD_REFUND" -> "Sent abroad returned";
            default -> kind;
        };
    }
}
