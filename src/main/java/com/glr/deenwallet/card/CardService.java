package com.glr.deenwallet.card;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.glr.deenwallet.settings.PlatformSettings;
import com.glr.deenwallet.user.User;
import com.glr.deenwallet.user.UserRepository;
import com.glr.deenwallet.userwallet.UserWalletService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Pay by card through LEOGC (CharrgPay hosted Checkout). The customer types the card on LEOGC's own page, so card numbers never reach
 * DeenWallet; we only keep the provider's card token and the masked number. Linking a card is a small dollar charge that goes into the
 * wallet (converted at the rate set in Admin). Adding money from a saved card is a dollar charge, credited in leones when LEOGC says it settled.
 * Settings in deenwallet.env: LEOGC_CHECKOUT_HOST, LEOGC_MERCHANT_KEY, LEOGC_PASSWORD. Everything else is in Admin, Fees and limits, Card payments.
 */
@Service
public class CardService {

    private static final Logger log = LoggerFactory.getLogger(CardService.class);
    private final ObjectMapper mapper = new ObjectMapper();

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final UserWalletService wallet;
    private final UserRepository users;

    @Value("${LEOGC_CHECKOUT_HOST:}")
    private String host;
    @Value("${LEOGC_MERCHANT_KEY:}")
    private String merchantKey;
    @Value("${LEOGC_PASSWORD:}")
    private String password;

    @Value("${app.public-base-url:https://api.deenwallapp.com}")
    private String publicBaseUrl;

    private volatile RestClient http;

    public CardService(JdbcTemplate jdbc, TransactionTemplate tx, UserWalletService wallet, UserRepository users) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.wallet = wallet;
        this.users = users;
    }

    public record CardView(UUID id, String masked, String brand, String expiry) { }

    public record Status(boolean enabled, BigDecimal rateSlePerUsd, BigDecimal linkUsd, BigDecimal minUsd, BigDecimal maxUsd, List<CardView> cards) { }

    public record Started(UUID chargeId, String redirectUrl) { }

    public record ChargeView(UUID id, String purpose, String status, long usdMinor, long sleMinor) { }

    // Settings
    private static BigDecimal rate() { return PlatformSettings.get(PlatformSettings.CARD_RATE); }

    public boolean enabled() {
        return !blank(host) && !blank(merchantKey) && !blank(password) && rate().signum() > 0;
    }

    private static boolean blank(String s) { return s == null || s.isBlank(); }

    public Status status(UUID userId) {
        return new Status(enabled(), rate(), PlatformSettings.get(PlatformSettings.CARD_LINK_USD), PlatformSettings.get(PlatformSettings.CARD_MIN_USD),
                PlatformSettings.get(PlatformSettings.CARD_MAX_USD), cards(userId));
    }

    public List<CardView> cards(UUID userId) {
        return jdbc.query("SELECT id, masked, brand, expiry FROM linked_cards WHERE user_id = ? ORDER BY created_at DESC",
                (rs, i) -> new CardView(rs.getObject("id", UUID.class), rs.getString("masked"), rs.getString("brand"), rs.getString("expiry")), userId);
    }

    public void removeCard(UUID userId, UUID cardId) {
        jdbc.update("DELETE FROM linked_cards WHERE id = ? AND user_id = ?", cardId, userId);
    }

    // Start
    /** Link a card: a small dollar charge on LEOGC's page that saves the card and goes into the wallet. */
    public Started startLink(UUID userId, String returnBase) {
        BigDecimal usd = PlatformSettings.get(PlatformSettings.CARD_LINK_USD);
        return start(userId, "LINK", usd, null, returnBase);
    }

    /** Add money from a saved card. */
    public Started startTopup(UUID userId, UUID cardId, BigDecimal usd, String returnBase) {
        if (usd == null) throw new IllegalArgumentException("Enter an amount.");
        usd = usd.setScale(2, RoundingMode.HALF_UP);
        if (usd.compareTo(PlatformSettings.get(PlatformSettings.CARD_MIN_USD)) < 0)
            throw new IllegalArgumentException("The smallest card payment is USD " + PlatformSettings.get(PlatformSettings.CARD_MIN_USD).toPlainString() + ".");
        if (usd.compareTo(PlatformSettings.get(PlatformSettings.CARD_MAX_USD)) > 0)
            throw new IllegalArgumentException("The largest card payment is USD " + PlatformSettings.get(PlatformSettings.CARD_MAX_USD).toPlainString() + ".");
        List<String> tok = jdbc.queryForList("SELECT card_token FROM linked_cards WHERE id = ? AND user_id = ?", String.class, cardId, userId);
        if (tok.isEmpty()) throw new IllegalArgumentException("That card is not linked any more. Please link it again.");
        return start(userId, "TOPUP", usd, cardId, returnBase, tok.get(0));
    }

    /**
     * Pay a service from a saved card. The card is charged in dollars for exactly what the payment needs (rounded UP to the cent); the leones land in the
     * balance when LEOGC says it settled and the app then makes the normal payment from the main account, so the customer's balance ends where it started.
     */
    public Started startPay(UUID userId, UUID cardId, long sleMinor, String returnBase) {
        if (sleMinor <= 0) throw new IllegalArgumentException("Nothing to pay.");
        if (rate().signum() <= 0) throw new IllegalStateException("Card payments are not available right now. Please try again later.");
        BigDecimal usd = BigDecimal.valueOf(sleMinor, 2).divide(rate(), 2, RoundingMode.UP);
        if (usd.signum() <= 0) usd = new BigDecimal("0.01");
        if (usd.compareTo(PlatformSettings.get(PlatformSettings.CARD_MAX_USD)) > 0)
            throw new IllegalArgumentException("The largest card payment is USD " + PlatformSettings.get(PlatformSettings.CARD_MAX_USD).toPlainString() + ".");
        List<String> tok = jdbc.queryForList("SELECT card_token FROM linked_cards WHERE id = ? AND user_id = ?", String.class, cardId, userId);
        if (tok.isEmpty()) throw new IllegalArgumentException("That card is not linked any more. Please link it again.");
        return start(userId, "PAY", usd, cardId, returnBase, tok.get(0));
    }

    private Started start(UUID userId, String purpose, BigDecimal usd, UUID cardId, String returnBase) {
        return start(userId, purpose, usd, cardId, returnBase, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    private com.glr.deenwallet.safety.MoneySafetyService safety;

    private Started start(UUID userId, String purpose, BigDecimal usd, UUID cardId, String returnBase, String cardToken) {
        safety.requireOpenForCustomers();
        if (!enabled()) throw new IllegalStateException("Card payments are not available right now. Please try again later.");
        User u = users.findById(userId).orElseThrow(() -> new IllegalArgumentException("User not found"));
        if (!u.isActive()) throw new IllegalStateException("Account is inactive. Please contact support.");
        if (u.isLocked()) throw new IllegalStateException("Account is locked. Please contact support.");
        if (!u.isEmailVerified()) throw new IllegalStateException("Please verify your email first.");

        long usdMinor = usd.movePointRight(2).setScale(0, RoundingMode.UNNECESSARY).longValueExact();
        long sleMinor = usd.multiply(rate()).setScale(2, RoundingMode.DOWN).movePointRight(2).longValueExact();
        if (sleMinor <= 0) throw new IllegalArgumentException("That amount is too small.");
        if ("PAY".equals(purpose)) wallet.requireRoomForCardPay(userId, sleMinor);   // the daily limit, before the card is charged for a payment that would be refused
        else wallet.requireRoomForCard(userId, sleMinor);   // the daily limit and the most the balance may hold, same as any other way of adding money

        Long open = jdbc.queryForObject("SELECT count(*) FROM card_charges WHERE user_id = ? AND status = 'PENDING' AND created_at > now() - interval '30 minutes'", Long.class, userId);
        if (open != null && open >= 3) throw new IllegalStateException("You have several card payments waiting. Please finish or wait a few minutes.");

        final UUID id = UUID.randomUUID();
        final String order = "dc" + id.toString().replace("-", "");
        final String note = "LINK".equals(purpose) ? "Card linking" : "PAY".equals(purpose) ? "Card payment" : "Added from card";
        jdbc.update("INSERT INTO card_charges (id, user_id, purpose, order_number, usd_minor, sle_minor, card_id, note) VALUES (?,?,?,?,?,?,?,?)",
                id, userId, purpose, order, usdMinor, sleMinor, cardId, note);

        String amount = usd.setScale(2, RoundingMode.HALF_UP).toPlainString();
        String desc = ("LINK".equals(purpose) ? "Link card" : "PAY".equals(purpose) ? "Payment" : "Add money");
        String base = returnBase == null ? "" : returnBase;
        Map<String, Object> orderNode = new LinkedHashMap<>();
        orderNode.put("number", order);
        orderNode.put("amount", amount);
        orderNode.put("currency", "USD");
        orderNode.put("description", desc);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("merchant_key", merchantKey.trim());
        body.put("operation", "purchase");
        body.put("order", orderNode);
        body.put("success_url", base + "?topup=1");
        body.put("cancel_url", base + "?cancel=1");
        body.put("callback_url", (publicBaseUrl == null ? "" : publicBaseUrl.trim().replaceAll("/+$", "")) + "/api/v1/webhooks/leogc");
        if ("LINK".equals(purpose)) body.put("req_token", true);
        else body.put("card_token", List.of(cardToken));
        body.put("hash", sign(order + amount + "USD" + desc));

        try {
            String json = client().post().uri(host.trim().replaceAll("/+$", "") + "/api/v1/session").contentType(MediaType.APPLICATION_JSON)
                    .body(mapper.writeValueAsString(body)).retrieve().body(String.class);
            JsonNode n = mapper.readTree(json == null ? "{}" : json);
            String url = n.path("redirect_url").asText("");
            if (url.isBlank()) {
                log.warn("Card checkout for {} returned no redirect: {}", order, json);
                fail(id);
                throw new IllegalStateException("Card payments are not available right now. Please try again later.");
            }
            return new Started(id, url);
        } catch (org.springframework.web.client.RestClientResponseException e) {
            log.warn("Card checkout rejected for {}: {} {}", order, e.getStatusCode().value(), e.getResponseBodyAsString());
            fail(id);
            throw new IllegalStateException("Card payments are not available right now. Please try again later.");
        } catch (org.springframework.web.client.ResourceAccessException e) {
            log.warn("Card checkout unreachable for {}: {}", order, e.getMessage());
            fail(id);
            throw new IllegalStateException("Card payments are not available right now. Please try again in a moment.");
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            fail(id);
            throw new IllegalStateException("Card payments are not available right now. Please try again later.");
        }
    }

    private void fail(UUID id) {
        jdbc.update("UPDATE card_charges SET status = 'FAILED' WHERE id = ? AND status = 'PENDING'", id);
    }

    public ChargeView charge(UUID userId, UUID id) {
        List<ChargeView> l = jdbc.query("SELECT id, purpose, status, usd_minor, sle_minor FROM card_charges WHERE id = ? AND user_id = ?",
                (rs, i) -> new ChargeView(rs.getObject("id", UUID.class), rs.getString("purpose"), rs.getString("status"), rs.getLong("usd_minor"), rs.getLong("sle_minor")), id, userId);
        if (l.isEmpty()) throw new IllegalArgumentException("Payment not found.");
        return l.get(0);
    }

    // Callback from LEOGC (the source of truth)
    /** Returns true when the callback is genuine (so the caller answers 200); false when the signature is wrong. */
    public boolean onCallback(Map<String, String> p) {
        if (!enabled()) return false;
        String id = nz(p.get("id")), order = nz(p.get("order_number")), amount = nz(p.get("order_amount")),
                cur = nz(p.get("order_currency")), desc = nz(p.get("order_description"));
        String expected = sign(id + order + amount + cur + desc);
        if (!constantEq(expected, nz(p.get("hash")).toLowerCase(Locale.ROOT))) {
            log.warn("Card callback with a wrong signature for order {}", order);
            return false;
        }
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT id, user_id, purpose, usd_minor, sle_minor, card_id, status, note FROM card_charges WHERE order_number = ?", order);
        if (rows.isEmpty()) return true;   // not ours; nothing to do
        Map<String, Object> c = rows.get(0);
        UUID chargeId = (UUID) c.get("id");
        UUID userId = (UUID) c.get("user_id");
        String status = nz(p.get("order_status")).toLowerCase(Locale.ROOT);
        if (!"settled".equals(status)) {
            if (status.equals("decline") || status.equals("declined") || status.equals("canceled") || status.equals("cancelled")) fail(chargeId);
            return true;   // pending / 3ds / redirect are not final
        }
        long usdMinor = ((Number) c.get("usd_minor")).longValue();
        long sleMinor = ((Number) c.get("sle_minor")).longValue();
        try {
            if (new BigDecimal(amount).movePointRight(2).compareTo(BigDecimal.valueOf(usdMinor)) != 0 || !"USD".equalsIgnoreCase(cur)) {
                log.error("Card callback amount mismatch for {}: got {} {} expected {} minor USD. NOT credited.", order, amount, cur, usdMinor);
                return true;
            }
        } catch (NumberFormatException e) {
            return true;
        }
        final boolean link = "LINK".equals(c.get("purpose"));
        final String token = nz(p.get("card_token"));
        final String masked = nz(p.get("card"));
        final String exp = nz(p.get("card_expiration_date"));
        Boolean credited = tx.execute(s -> {
            if (jdbc.update("UPDATE card_charges SET status = 'SETTLED', settled_at = now(), provider_payment_id = ? WHERE id = ? AND status = 'PENDING'", clip(id, 64), chargeId) != 1) return false;
            if (link && !token.isBlank()) {
                jdbc.update("INSERT INTO linked_cards (id, user_id, card_token, masked, brand, expiry) VALUES (?,?,?,?,?,?) ON CONFLICT (user_id, card_token) DO NOTHING",
                        UUID.randomUUID(), userId, clip(token, 64), clip(masked.isBlank() ? "Card" : masked, 32), brand(masked), clip(exp, 10));
            }
            wallet.creditFromCard(userId, chargeId, sleMinor, String.valueOf(c.get("note")));
            return true;
        });
        if (Boolean.TRUE.equals(credited)) {
            log.info("Card payment {} settled: {} minor SLE to user {}", order, sleMinor, userId);
            if (!"PAY".equals(c.get("purpose"))) wallet.notifyCardCredit(userId, sleMinor);   // a payment from the card is used at once, so no "money added" notice
        }
        return true;
    }

    // Helpers
    private RestClient client() {
        RestClient c = http;
        if (c == null) {
            var f = new org.springframework.http.client.JdkClientHttpRequestFactory(java.net.http.HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build());
            f.setReadTimeout(Duration.ofSeconds(20));
            c = RestClient.builder().requestFactory(f).build();
            http = c;
        }
        return c;
    }

    /** sha1(md5(UPPERCASE(text + password))), lowercase hex, as LEOGC requires. */
    private String sign(String text) {
        String md5 = hex(digest("MD5", (text + password.trim()).toUpperCase(Locale.ROOT)));
        return hex(digest("SHA-1", md5));
    }

    private static byte[] digest(String alg, String s) {
        try {
            return MessageDigest.getInstance(alg).digest(s.getBytes(StandardCharsets.UTF_8));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    private static boolean constantEq(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private static String nz(String s) { return s == null ? "" : s; }

    private static String clip(String s, int n) { return s == null ? null : (s.length() > n ? s.substring(0, n) : s); }

    static String brand(String masked) {
        String m = masked == null ? "" : masked.trim();
        if (m.startsWith("4")) return "Visa";
        if (m.startsWith("5") || m.startsWith("2")) return "Mastercard";
        if (m.startsWith("34") || m.startsWith("37")) return "Amex";
        return "Card";
    }
}
