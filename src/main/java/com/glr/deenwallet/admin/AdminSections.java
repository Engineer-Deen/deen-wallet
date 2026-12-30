package com.glr.deenwallet.admin;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The parts of the admin app a super admin can switch on or off for an individual admin. */
public final class AdminSections {

    private AdminSections() { }

    /** key -> plain name shown to people. */
    public static final Map<String, String> LABELS = new LinkedHashMap<>();
    static {
        LABELS.put("users", "Users");
        LABELS.put("kyc", "KYC Verification");
        LABELS.put("failed-payouts", "Failed Payouts");
        LABELS.put("waec", "WAEC Pins");
        LABELS.put("wallet", "Wallet");
        LABELS.put("messaging", "Messaging");
        LABELS.put("errors", "Error Logs");
        LABELS.put("payment-links", "Payment Links");
        LABELS.put("crypto", "Crypto Orders");
        LABELS.put("send-abroad", "Send Abroad");
        LABELS.put("abroad", "Receive Abroad");
        LABELS.put("agents", "Agents");
        LABELS.put("transactions", "Transaction History");
    }

    /** Which section a request belongs to, or null when it is open to every admin. */
    public static String keyForPath(String method, String path) {
        if (path == null) return null;
        if (path.startsWith("/api/admin/kyc")) return "kyc";
        if (path.startsWith("/api/admin/transactions/history") || path.startsWith("/api/admin/transactions/agents")) return "transactions";
        if (path.startsWith("/api/admin/failed-payouts")) return "failed-payouts";
        if (path.startsWith("/api/admin/payment-links")) return "payment-links";
        if (path.startsWith("/api/admin/crypto")) return "crypto";
        if (path.startsWith("/api/admin/cross-border")) return "send-abroad";
        if (path.startsWith("/api/admin/agent-abroad")) return "send-abroad";
        if (path.startsWith("/api/admin/abroad")) return "abroad";
        if (path.equals("/api/admin/agents") || path.startsWith("/api/admin/agents/")) return "agents";
        if (path.startsWith("/api/admin/waec")) return "waec";
        if (path.startsWith("/api/admin/wallet")) return "wallet";
        if (path.startsWith("/api/admin/mail") || path.startsWith("/api/admin/tickets") || path.equals("/api/admin/notifications")) return "messaging";
        if (path.startsWith("/api/admin/errors") && !"POST".equals(method)) return "errors";
        if (path.equals("/api/admin/users") || path.startsWith("/api/admin/users/") || path.startsWith("/api/support/")) return "users";
        return null;
    }

    /** Reads a comma-separated list of section keys, dropping blanks, duplicates and unknown keys. */
    public static List<String> parse(String csv) {
        List<String> out = new ArrayList<>();
        if (csv == null || csv.isBlank()) return out;
        for (String s : csv.split(",")) {
            String k = s.trim();
            if (!k.isEmpty() && LABELS.containsKey(k) && !out.contains(k)) out.add(k);
        }
        return out;
    }

    /** Turns section keys back into the comma-separated form that is stored. */
    public static String join(List<String> keys) {
        return String.join(",", keys);
    }
}
