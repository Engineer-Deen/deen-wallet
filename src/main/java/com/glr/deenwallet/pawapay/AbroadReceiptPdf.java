package com.glr.deenwallet.pawapay;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Draws the one-page PDF receipt of a payment from abroad (no library needed: plain text, standard fonts). */
final class AbroadReceiptPdf {

    private AbroadReceiptPdf() { }

    static byte[] build(String amountLine, String when, List<String[]> rows) {
        StringBuilder c = new StringBuilder();
        c.append("0.047 0.165 0.2 rg 0 722 595 120 re f\n");
        text(c, "F2", 24, 1, 1, 1, 40, 796, "DeenWallet Transfer");
        text(c, "F1", 12.5, 0.82, 0.9, 0.93, 40, 772, "Payment receipt");
        text(c, "F2", 22, 1, 1, 1, 40, 740, amountLine);
        text(c, "F2", 16, 0.118, 0.518, 0.286, 40, 686, "Payment successful");
        text(c, "F1", 10.5, 0.4, 0.46, 0.5, 40, 668, when);
        double y = 632;
        for (String[] r : rows) {
            if (r == null || r.length < 2 || r[1] == null || r[1].isBlank()) continue;
            List<String> lines = wrap(r[1], 50);
            if (y - 15.0 * lines.size() < 70) break;
            c.append("0.85 0.91 0.93 RG 0.8 w 40 ").append(n(y + 17)).append(" m 555 ").append(n(y + 17)).append(" l S\n");
            text(c, "F1", 11, 0.27, 0.38, 0.42, 40, y, r[0]);
            for (String ln : lines) {
                text(c, "F2", 11.5, 0.05, 0.16, 0.2, 215, y, ln);
                y -= 15;
            }
            y -= 12;
        }
        text(c, "F1", 10, 0.4, 0.46, 0.5, 40, 48, "Keep this receipt as proof of your payment. DeenWallet Transfer");

        ByteArrayOutputStream o = new ByteArrayOutputStream();
        List<Integer> off = new ArrayList<>();
        put(o, "%PDF-1.4\n");
        obj(o, off, 1, "<< /Type /Catalog /Pages 2 0 R >>");
        obj(o, off, 2, "<< /Type /Pages /Kids [3 0 R] /Count 1 >>");
        obj(o, off, 3, "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 595 842] /Resources << /Font << /F1 5 0 R /F2 6 0 R >> >> /Contents 4 0 R >>");
        byte[] content = c.toString().getBytes(StandardCharsets.ISO_8859_1);
        off.add(o.size());
        put(o, "4 0 obj\n<< /Length " + content.length + " >>\nstream\n");
        o.writeBytes(content);
        put(o, "\nendstream\nendobj\n");
        obj(o, off, 5, "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding /WinAnsiEncoding >>");
        obj(o, off, 6, "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica-Bold /Encoding /WinAnsiEncoding >>");
        int xref = o.size();
        StringBuilder x = new StringBuilder("xref\n0 7\n0000000000 65535 f \n");
        for (int p : off) x.append(String.format(Locale.ROOT, "%010d 00000 n \n", p));
        x.append("trailer\n<< /Size 7 /Root 1 0 R >>\nstartxref\n").append(xref).append("\n%%EOF\n");
        put(o, x.toString());
        return o.toByteArray();
    }

    private static void obj(ByteArrayOutputStream o, List<Integer> off, int id, String body) {
        off.add(o.size());
        put(o, id + " 0 obj\n" + body + "\nendobj\n");
    }

    private static void put(ByteArrayOutputStream o, String s) {
        o.writeBytes(s.getBytes(StandardCharsets.ISO_8859_1));
    }

    private static void text(StringBuilder c, String font, double size, double r, double g, double b, double x, double y, String s) {
        c.append("BT /").append(font).append(' ').append(n(size)).append(" Tf ").append(n(r)).append(' ').append(n(g)).append(' ').append(n(b))
                .append(" rg ").append(n(x)).append(' ').append(n(y)).append(" Td (").append(esc(s)).append(") Tj ET\n");
    }

    private static String n(double v) {
        return String.format(Locale.ROOT, "%.2f", v);
    }

    /** Only characters of the standard Latin set are drawn; anything else becomes a question mark. */
    private static String esc(String s) {
        StringBuilder b = new StringBuilder();
        for (char ch : (s == null ? "" : s).toCharArray()) {
            if (ch < 32 || ch == 127) b.append(' ');
            else if (ch > 255) b.append('?');
            else if (ch == '(' || ch == ')' || ch == '\\') b.append('\\').append(ch);
            else b.append(ch);
        }
        return b.toString();
    }

    private static List<String> wrap(String s, int max) {
        List<String> out = new ArrayList<>();
        StringBuilder line = new StringBuilder();
        for (String w : s.trim().split("\\s+")) {
            while (w.length() > max) {
                if (line.length() > 0) { out.add(line.toString()); line.setLength(0); }
                out.add(w.substring(0, max));
                w = w.substring(max);
            }
            if (line.length() + w.length() + (line.length() > 0 ? 1 : 0) > max) { out.add(line.toString()); line.setLength(0); }
            if (line.length() > 0) line.append(' ');
            line.append(w);
        }
        if (line.length() > 0) out.add(line.toString());
        return out;
    }
}
