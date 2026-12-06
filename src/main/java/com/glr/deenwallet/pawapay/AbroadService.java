package com.glr.deenwallet.pawapay;

import com.fasterxml.jackson.databind.JsonNode;
import com.glr.deenwallet.kyc.KycLimitService;
import com.glr.deenwallet.settings.AppSetting;
import com.glr.deenwallet.settings.AppSettingRepository;
import com.glr.deenwallet.user.User;
import com.glr.deenwallet.user.UserRepository;
import com.glr.deenwallet.userwallet.UserWalletService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Receive from Abroad. A verified customer has one permanent link. Someone in a pawaPay country opens the DeenWallet-branded page,
 * types the amount in their own currency and pays with their mobile money (a pawaPay deposit). When pawaPay says the deposit is
 * COMPLETED, the customer's DeenWallet balance is credited in leones, exactly once.
 *
 * The deposit id is saved before pawaPay is called, so a repeated call can never charge twice. A callback is only a nudge: the real
 * status is always read from pawaPay (advance), and every open payment is also checked every 30 seconds.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AbroadService {

    static final String SWITCH_KEY = "abroad_enabled";
    static final String OFF_KEY = "abroad_off_providers";
    static final String LIMIT_PAYMENT_KEY = "abroad_limit_payment";
    static final String LIMIT_DAY_KEY = "abroad_limit_day";
    static final String LIMIT_MONTH_KEY = "abroad_limit_month";
    private static final String ALPHABET = "abcdefghjkmnpqrstuvwxyz23456789";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final BigDecimal MAX_AMOUNT = new BigDecimal("1000000000");

    private final AbroadLinkRepository links;
    private final AbroadPaymentRepository payments;
    private final AbroadCatalog catalog;
    private final AbroadRates rates;
    private final CrossBorderAvailability availability;
    private final PawaPayClient client;
    private final PawaPayProperties props;
    private final UserWalletService wallet;
    private final UserRepository users;
    private final KycLimitService kyc;
    private final AppSettingRepository settings;
    private final TransactionTemplate tx;

    // The payer page lives on the app address (like the old /p/ links). The pay.deenwallapp.com address only forwards the short
    // payment-link codes, so /r/<code> would give a 404 there. Set ABROAD_LINK_BASE_URL to use another address that serves /r/.
    @Value("${ABROAD_LINK_BASE_URL:https://api.deenwallapp.com}")
    private String linkBase;

    private final Map<UUID, Long> lastCheck = new ConcurrentHashMap<>();

    public record StartRequest(String provider, String currency, BigDecimal amount, String phone, String senderName, String authCode) { }

    // Switches
    public boolean switchOn() {
        return settings.findById(SWITCH_KEY).map(s -> !"false".equals(s.getValue())).orElse(true);
    }

    public boolean serviceOn() {
        return props.enabled() && switchOn();
    }

    public void setSwitch(boolean on) {
        put(SWITCH_KEY, on ? "true" : "false");
    }

    public Set<String> offProviders() {
        String v = settings.findById(OFF_KEY).map(AppSetting::getValue).orElse("");
        Set<String> out = new TreeSet<>();
        for (String p : v.split(",")) if (!p.isBlank()) out.add(p.trim());
        return out;
    }

    public void setOffProviders(Collection<String> providers) {
        TreeSet<String> clean = new TreeSet<>();
        for (String p : providers) if (p != null && p.matches("^[A-Z0-9_]{3,40}$")) clean.add(p);
        String joined = String.join(",", clean);
        if (joined.length() > 480) throw new IllegalArgumentException("Too many providers are switched off.");
        put(OFF_KEY, joined);
    }

    // Limits a customer can receive through the link, in minor units of SLE. Not set = no limit.
    private Long limit(String key) {
        String v = settings.findById(key).map(AppSetting::getValue).orElse("");
        if (v == null || v.isBlank()) return null;
        try {
            long n = Long.parseLong(v.trim());
            return n > 0 ? n : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    public Map<String, Object> limits() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("perPaymentMinor", limit(LIMIT_PAYMENT_KEY));
        m.put("perDayMinor", limit(LIMIT_DAY_KEY));
        m.put("perMonthMinor", limit(LIMIT_MONTH_KEY));
        return m;
    }

    /** Amounts in SLE; null or 0 removes that limit. */
    public void setLimits(BigDecimal perPayment, BigDecimal perDay, BigDecimal perMonth) {
        String a = limitText(perPayment), b = limitText(perDay), c = limitText(perMonth);
        put(LIMIT_PAYMENT_KEY, a);
        put(LIMIT_DAY_KEY, b);
        put(LIMIT_MONTH_KEY, c);
    }

    private static String limitText(BigDecimal v) {
        if (v == null || v.signum() == 0) return "";
        if (v.signum() < 0 || v.scale() > 2 || v.compareTo(new BigDecimal("10000000000")) > 0) throw new IllegalArgumentException("A limit must be an amount in SLE (up to 2 decimals), or empty for no limit.");
        return String.valueOf(v.movePointRight(2).longValueExact());
    }

    private static String sle(long minor) {
        return "SLE " + BigDecimal.valueOf(minor, 2).toPlainString();
    }

    private void checkLimits(UUID receiver, long receiveMinor, String receiverName) {
        String first = receiverName == null || receiverName.isBlank() ? "This person" : receiverName.trim().split(" ")[0];
        Long perPayment = limit(LIMIT_PAYMENT_KEY);
        if (perPayment != null && receiveMinor > perPayment) {
            throw new IllegalArgumentException("That is more than " + first + " can receive in one payment (up to " + sle(perPayment) + "). Please send less.");
        }
        java.time.ZonedDateTime now = java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC);
        Long perDay = limit(LIMIT_DAY_KEY);
        if (perDay != null) {
            long used = payments.committedSince(receiver, now.truncatedTo(ChronoUnit.DAYS).toInstant());
            if (used + receiveMinor > perDay) {
                throw new IllegalArgumentException(first + " can receive up to " + sle(Math.max(0L, perDay - used)) + " more today. Please send less or try tomorrow.");
            }
        }
        Long perMonth = limit(LIMIT_MONTH_KEY);
        if (perMonth != null) {
            long used = payments.committedSince(receiver, now.withDayOfMonth(1).truncatedTo(ChronoUnit.DAYS).toInstant());
            if (used + receiveMinor > perMonth) {
                throw new IllegalArgumentException(first + " can receive up to " + sle(Math.max(0L, perMonth - used)) + " more this month. Please send less or try next month.");
            }
        }
    }

    private void put(String key, String value) {
        AppSetting s = settings.findById(key).orElseGet(() -> AppSetting.builder().key(key).build());
        s.setValue(value.isEmpty() ? " " : value);   // the column is NOT NULL; a blank means "none"
        s.setUpdatedAt(Instant.now());
        settings.save(s);
    }

    // The customer's link
    public String linkUrl(AbroadLink l) {
        String base = linkBase.endsWith("/") ? linkBase.substring(0, linkBase.length() - 1) : linkBase;
        return base + "/r/" + l.getSlug();
    }

    public Map<String, Object> userOverview(UUID uid) {
        Map<String, Object> m = new LinkedHashMap<>();
        boolean verified = kyc.isVerified(uid);
        m.put("enabled", serviceOn());
        m.put("verified", verified);
        Optional<AbroadLink> l = links.findByUserIdAndActiveTrue(uid);
        if (l.isPresent()) {
            Map<String, Object> lv = new LinkedHashMap<>();
            lv.put("url", linkUrl(l.get()));
            lv.put("name", l.get().getDisplayName());
            lv.put("createdAt", l.get().getCreatedAt());
            m.put("link", lv);
        }
        Instant monthStart = java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC).withDayOfMonth(1).truncatedTo(ChronoUnit.DAYS).toInstant();
        m.put("monthTotalMinor", payments.receivedSince(uid, monthStart));
        m.put("limits", limits());
        List<Map<String, Object>> list = new ArrayList<>();
        for (AbroadPayment p : payments.findByUserIdOrderByCreatedAtDesc(uid, PageRequest.of(0, 50))) list.add(userRow(p));
        m.put("payments", list);
        return m;
    }

    private Map<String, Object> userRow(AbroadPayment p) {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("id", p.getId());
        o.put("status", p.getStatus());
        o.put("senderName", p.getSenderName());
        o.put("senderPhone", p.getPayerPhone());
        o.put("country", p.getCountry());
        o.put("provider", p.getProvider());
        o.put("sendAmount", p.getSendAmount().toPlainString());
        o.put("sendCurrency", p.getSendCurrency());
        o.put("receiveMinor", p.getReceiveMinor());
        o.put("rate", p.getRate().stripTrailingZeros().toPlainString());
        o.put("createdAt", p.getCreatedAt());
        o.put("completedAt", p.getCompletedAt());
        return o;
    }

    /** Gets the customer's link, making it the first time. Only a verified customer with a name on the account can have one. */
    public AbroadLink getOrCreateLink(UUID uid) {
        Optional<AbroadLink> existing = links.findByUserIdAndActiveTrue(uid);
        if (existing.isPresent()) return existing.get();
        requireEligible(uid);
        try {
            AbroadLink made = tx.execute(s -> links.findByUserIdAndActiveTrue(uid).orElseGet(() -> links.save(newLink(uid))));
            if (made == null) throw new IllegalStateException("Could not create the link.");
            return made;
        } catch (DataIntegrityViolationException dup) {
            return links.findByUserIdAndActiveTrue(uid).orElseThrow(() -> dup);
        }
    }

    /** Makes a brand new link and switches the old one off (for a customer who shared the old one by mistake). */
    public AbroadLink replaceLink(UUID uid) {
        requireEligible(uid);
        AbroadLink made = tx.execute(s -> {
            links.findByUserIdAndActiveTrue(uid).ifPresent(old -> {
                old.setActive(false);
                old.setReplacedAt(Instant.now());
                links.saveAndFlush(old);   // flushed first: only one active link per customer is allowed
            });
            return links.save(newLink(uid));
        });
        if (made == null) throw new IllegalStateException("Could not create the link.");
        return made;
    }

    private void requireEligible(UUID uid) {
        if (!serviceOn()) throw new IllegalStateException("Receive from Abroad is not available right now.");
        User u = users.findById(uid).orElseThrow(() -> new IllegalArgumentException("User not found"));
        if (!u.isActive() || u.isLocked()) throw new IllegalStateException("Your account cannot use this service. Please contact support.");
        if (!kyc.isVerified(uid)) throw new com.glr.deenwallet.kyc.KycRequiredException("Complete your identity verification (KYC) to receive money from abroad.");
        if (u.getFullName() == null || u.getFullName().isBlank()) throw new IllegalStateException("Your account has no name. Please contact support.");
    }

    private AbroadLink newLink(UUID uid) {
        User u = users.findById(uid).orElseThrow(() -> new IllegalArgumentException("User not found"));
        AbroadLink l = new AbroadLink();
        l.setId(UUID.randomUUID());
        l.setUserId(uid);
        String name = u.getFullName().trim().replaceAll("\\s+", " ");
        l.setDisplayName(name.length() > 120 ? name.substring(0, 120) : name);
        l.setActive(true);
        for (int i = 0; i < 10; i++) {
            StringBuilder b = new StringBuilder(10);
            for (int k = 0; k < 10; k++) b.append(ALPHABET.charAt(RANDOM.nextInt(ALPHABET.length())));
            if (!links.existsBySlug(b.toString())) {
                l.setSlug(b.toString());
                return l;
            }
        }
        throw new IllegalStateException("Could not create a link. Please try again.");
    }

    // The public payer page
    private AbroadLink openLink(String slug) {
        String msg = "This payment link is not available.";
        if (slug == null || !slug.matches("^[a-z0-9]{6,24}$")) throw new IllegalArgumentException(msg);
        AbroadLink l = links.findBySlugAndActiveTrue(slug).orElseThrow(() -> new IllegalArgumentException(msg));
        User u = users.findById(l.getUserId()).orElse(null);
        if (u == null || !u.isActive() || u.isLocked() || !kyc.isVerified(u.getId())) throw new IllegalArgumentException(msg);
        return l;
    }

    private boolean offered(AbroadCatalog.Option o, Set<String> off, Map<String, BigDecimal> rateOf) {
        return !off.contains(o.provider()) && !CrossBorderAvailability.blocks(availability.deposit(o.provider())) && rateOf.get(o.currency()) != null;
    }

    /** Every usable customer rate in one query (the page lists many providers). */
    private Map<String, BigDecimal> rateMap() {
        Map<String, BigDecimal> m = new HashMap<>();
        for (AbroadRate r : rates.all()) {
            BigDecimal v = rates.effective(r);
            if (v != null) m.put(r.getCurrency(), v);
        }
        return m;
    }

    /** What the payer page shows: the receiver's name and the countries, providers, currencies and rates that can be used right now. */
    public Map<String, Object> publicView(String slug) {
        AbroadLink l = openLink(slug);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", l.getDisplayName());
        m.put("available", serviceOn());
        if (!serviceOn()) return m;
        Set<String> off = offProviders();
        Map<String, BigDecimal> rateOf = rateMap();
        Map<String, Map<String, Object>> byCountry = new LinkedHashMap<>();
        for (AbroadCatalog.Option o : catalog.options()) {
            if (!offered(o, off, rateOf)) continue;
            Map<String, Object> c = byCountry.computeIfAbsent(o.country(), k -> {
                Map<String, Object> x = new LinkedHashMap<>();
                x.put("country", o.country());
                x.put("name", o.countryName());
                x.put("prefix", o.prefix());
                x.put("flag", o.flag());
                int[] len = CrossBorderNumbers.length(o.prefix());
                x.put("numberMin", len[0]);
                x.put("numberMax", len[1]);
                x.put("providers", new ArrayList<Map<String, Object>>());
                return x;
            });
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("provider", o.provider());
            p.put("name", o.providerName());
            p.put("logo", o.logo());
            p.put("currency", o.currency());
            p.put("min", o.min() == null ? null : o.min().toPlainString());
            p.put("max", o.max() == null ? null : o.max().toPlainString());
            p.put("decimals", o.decimals());
            p.put("authType", o.authType());
            p.put("rate", rateOf.get(o.currency()).stripTrailingZeros().toPlainString());
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> ps = (List<Map<String, Object>>) c.get("providers");
            ps.add(p);
        }
        m.put("countries", new ArrayList<>(byCountry.values()));
        return m;
    }

    /** Starts a payment. Everything is checked and priced here; the page only displays. */
    public Map<String, Object> start(String slug, StartRequest in) {
        AbroadLink l = openLink(slug);
        if (!serviceOn()) throw new IllegalStateException("This service is not available right now. Please try again later.");
        if (in == null || in.provider() == null || in.currency() == null) throw new IllegalArgumentException("Choose how you want to pay.");
        AbroadCatalog.Option o = catalog.find(in.provider(), in.currency())
                .orElseThrow(() -> new IllegalArgumentException("That payment method is not available."));
        if (!offered(o, offProviders(), rateMap())) throw new IllegalStateException("That payment method is not available right now. Please try another or try later.");

        BigDecimal amount = in.amount();
        if (amount == null || amount.signum() <= 0 || amount.scale() > o.decimals() || amount.compareTo(MAX_AMOUNT) > 0) {
            throw new IllegalArgumentException(o.decimals() == 0 ? "Enter a whole amount." : "Enter a valid amount (up to " + o.decimals() + " decimals).");
        }
        if (o.min() != null && amount.compareTo(o.min()) < 0) throw new IllegalArgumentException("The smallest amount is " + o.min().toPlainString() + " " + o.currency() + ".");
        if (o.max() != null && amount.compareTo(o.max()) > 0) throw new IllegalArgumentException("The largest amount is " + o.max().toPlainString() + " " + o.currency() + ".");
        BigDecimal rate = rates.rateFor(o.currency());
        if (rate == null) throw new IllegalStateException("This currency is not available right now.");
        BigDecimal minorD = amount.multiply(rate).movePointRight(2).setScale(0, RoundingMode.DOWN);
        if (minorD.compareTo(BigDecimal.valueOf(100)) < 0) throw new IllegalArgumentException("The amount is too small.");
        if (minorD.compareTo(BigDecimal.valueOf(Long.MAX_VALUE / 4)) > 0) throw new IllegalArgumentException("The amount is too large.");
        long receiveMinor = minorD.longValueExact();
        checkLimits(l.getUserId(), receiveMinor, l.getDisplayName());

        String msisdn = CrossBorderNumbers.normalize(o.prefix(), in.phone());
        String name = in.senderName() == null ? "" : in.senderName().replaceAll("[\\p{Cntrl}<>]", " ").replaceAll("\\s+", " ").trim();
        if (name.length() < 2) throw new IllegalArgumentException("Enter your name.");
        if (name.length() > 60) name = name.substring(0, 60);
        String authCode = null;
        if ("PREAUTH".equals(o.authType())) {
            authCode = in.authCode() == null ? "" : in.authCode().trim();
            if (!authCode.matches("^[0-9]{3,12}$")) throw new IllegalArgumentException("Enter the code you got from your mobile money provider.");
        }
        Instant now = Instant.now();
        if (payments.countByLinkIdAndCreatedAtAfter(l.getId(), now.minus(1, ChronoUnit.HOURS)) >= 60
                || payments.countByPayerPhoneAndStatusAndCreatedAtAfter(msisdn, AbroadPayment.PENDING, now.minus(10, ChronoUnit.MINUTES)) >= 3) {
            throw new com.glr.deenwallet.transaction.TooManyRequestsException("Too many attempts. Please wait a few minutes and try again.");
        }

        AbroadPayment p = new AbroadPayment();
        p.setId(UUID.randomUUID());
        p.setLinkId(l.getId());
        p.setUserId(l.getUserId());
        p.setStatus(AbroadPayment.PENDING);
        p.setSendAmount(amount);
        p.setSendCurrency(o.currency());
        p.setRate(rate);
        p.setReceiveMinor(receiveMinor);
        p.setCountry(o.country());
        p.setProvider(o.provider());
        p.setAuthType(o.authType());
        p.setPayerPhone(msisdn);
        p.setSenderName(name);
        p.setDepositId(UUID.randomUUID());
        // One receiver at a time while the limits are checked again and the payment saved, so two payers at the same moment
        // cannot both pass the daily or monthly limit. The lock is held only for this short step, never during the pawaPay call.
        final AbroadPayment toSave = p;
        final String receiverName = l.getDisplayName();
        p = tx.execute(s -> {
            users.findByIdForUpdate(toSave.getUserId());
            checkLimits(toSave.getUserId(), toSave.getReceiveMinor(), receiverName);
            return payments.save(toSave);   // saved BEFORE pawaPay is called
        });

        String back = linkUrl(l) + "?paid=" + p.getId();
        try {
            PawaPayResponse r = client.initiateDeposit(p.getDepositId(), o.provider(), msisdn, amount.toPlainString(), o.currency(),
                    "AB" + p.getId().toString().replace("-", "").substring(0, 14), "DeenWallet Transfer",
                    authCode, "REDIRECT_AUTH".equals(o.authType()) ? back : null, "REDIRECT_AUTH".equals(o.authType()) ? back : null);
            if (r.accepted()) {
                p.setDepositStatus("ACCEPTED");
                String url = r.json().path("authorizationUrl").asText("");
                if (!url.isBlank() && url.startsWith("https://")) p.setAuthUrl(url);
                payments.save(p);
            } else {
                log.warn("pawaPay did not accept abroad payment {}: HTTP {} {} {}", p.getId(), r.http(), r.status(), r.failureCode());
                fail(p.getId(), r.failureCode(), friendly(r.failureCode()));
            }
        } catch (PawaPayUnavailableException e) {
            // The outcome is unknown: it stays PENDING and the status check decides (NOT_FOUND there means it never started).
            log.warn("pawaPay did not answer for abroad payment {}: {}", p.getId(), e.getMessage());
        }
        return publicView(payments.findById(p.getId()).orElse(p));
    }

    private static String friendly(String code) {
        if (code == null) code = "";
        return switch (code) {
            case "PAYER_NOT_FOUND", "INVALID_PHONE_NUMBER" -> "That mobile money number was not found. Check the number and the provider.";
            case "AMOUNT_OUT_OF_BOUNDS", "INVALID_AMOUNT" -> "That amount is not allowed for this provider.";
            case "PAYER_LIMIT_REACHED" -> "Your mobile money limit has been reached.";
            case "PROVIDER_TEMPORARILY_UNAVAILABLE", "DEPOSITS_NOT_ALLOWED" -> "This provider is not available right now. Try again later.";
            default -> "The payment could not be started. Check your number and try again.";
        };
    }

    private Map<String, Object> publicView(AbroadPayment p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("paymentId", p.getId());
        m.put("status", p.getStatus());
        m.put("sendAmount", p.getSendAmount().toPlainString());
        m.put("sendCurrency", p.getSendCurrency());
        m.put("receiveAmount", BigDecimal.valueOf(p.getReceiveMinor(), 2).toPlainString());
        m.put("rate", p.getRate().stripTrailingZeros().toPlainString());
        m.put("authType", p.getAuthType());
        // For the receipt the payer can download. The number is hidden except the last 4 digits.
        m.put("reference", "DW-" + p.getId().toString().replace("-", "").substring(0, 10).toUpperCase());
        m.put("senderName", p.getSenderName());
        String ph = p.getPayerPhone() == null ? "" : p.getPayerPhone();
        m.put("senderPhone", ph.length() > 4 ? "+" + ph.substring(0, Math.min(3, ph.length() - 4)) + " ****" + ph.substring(ph.length() - 4) : "");
        m.put("provider", p.getProvider());
        m.put("country", p.getCountry());
        m.put("receiver", links.findById(p.getLinkId()).map(AbroadLink::getDisplayName).orElse(""));
        m.put("createdAt", p.getCreatedAt());
        m.put("completedAt", p.getCompletedAt());
        if (AbroadPayment.PENDING.equals(p.getStatus()) && p.getAuthUrl() != null) m.put("authUrl", p.getAuthUrl());
        m.put("message", switch (p.getStatus()) {
            case AbroadPayment.COMPLETED -> "Payment received. The money is now in the receiver's DeenWallet.";
            case AbroadPayment.FAILED -> p.getFailureMessage() == null ? "The payment did not go through." : p.getFailureMessage();
            case AbroadPayment.REVIEW -> "Your payment is being checked. If money left your account it will be sorted out.";
            default -> "REDIRECT_AUTH".equals(p.getAuthType()) ? "Continue on your provider's page to approve the payment."
                    : "PREAUTH".equals(p.getAuthType()) ? "Approve the payment on your phone."
                    : "Check your phone and approve the payment (enter your PIN if asked).";
        });
        return m;
    }

    /** The payer page asks for this every few seconds while waiting. pawaPay is asked at most once every 3 seconds per payment. */
    public Map<String, Object> publicStatus(String slug, UUID paymentId) {
        AbroadLink l = links.findBySlugAndActiveTrue(slug == null ? "" : slug).orElse(null);
        AbroadPayment p = payments.findById(paymentId).orElse(null);
        if (l == null && p != null) l = links.findById(p.getLinkId()).orElse(null);
        if (p == null || l == null || !p.getLinkId().equals(l.getId())) throw new IllegalArgumentException("Payment not found.");
        if (AbroadPayment.PENDING.equals(p.getStatus())) {
            long nowMs = System.currentTimeMillis();
            Long last = lastCheck.get(p.getId());
            if (last == null || nowMs - last > 3000) {
                if (lastCheck.size() > 5000) lastCheck.clear();
                lastCheck.put(p.getId(), nowMs);
                AbroadPayment fresh = advance(p.getId());
                if (fresh != null) p = fresh;
            }
        }
        return publicView(p);
    }

    // Following the payment
    /** A callback says "look at this deposit"; the real status is read from pawaPay. */
    public void onDeposit(UUID depositId) {
        payments.findByDepositId(depositId).ifPresent(p -> advance(p.getId()));
    }

    @Scheduled(fixedDelay = 30_000, initialDelay = 70_000)
    public void checkOpenPayments() {
        if (!props.enabled()) return;
        Instant now = Instant.now();
        for (AbroadPayment p : payments.findOpen(now.minus(3, ChronoUnit.DAYS), now.minusSeconds(15), PageRequest.of(0, 50))) {
            try {
                advance(p.getId());
            } catch (RuntimeException e) {
                log.warn("Could not check abroad payment {}: {}", p.getId(), e.toString());
            }
        }
    }

    /** Reads the deposit from pawaPay and moves the payment forward. Safe to call any number of times. */
    public AbroadPayment advance(UUID id) {
        AbroadPayment p = payments.findById(id).orElse(null);
        if (p == null || !AbroadPayment.PENDING.equals(p.getStatus()) || !props.enabled()) return p;
        PawaPayResponse r;
        try {
            r = client.checkDeposit(p.getDepositId());
        } catch (PawaPayUnavailableException e) {
            return p;
        }
        if (r.notFound()) {
            // Right after the call the deposit may not be visible yet; after three minutes "not found" means it never started.
            if (p.getCreatedAt().isBefore(Instant.now().minusSeconds(180))) return fail(id, "NOT_FOUND", "The payment was never started. Please try again.");
            return p;
        }
        if (!r.found()) return p;
        JsonNode d = r.data();
        String st = r.dataStatus();
        if ("COMPLETED".equals(st)) {
            BigDecimal paid = number(d.path("amount"));
            String cur = d.path("currency").asText("");
            if ((paid != null && paid.compareTo(p.getSendAmount()) != 0) || (!cur.isBlank() && !cur.equals(p.getSendCurrency()))) {
                log.error("Abroad payment {}: pawaPay reports {} {} but {} {} was asked - NOT credited, needs review",
                        p.getId(), paid, cur, p.getSendAmount(), p.getSendCurrency());
                return mark(id, AbroadPayment.REVIEW, "AMOUNT_MISMATCH", "pawaPay reports a different amount.", "COMPLETED");
            }
            return complete(id, d.path("providerTransactionId").asText(""));
        }
        if ("FAILED".equals(st) || "REJECTED".equals(st)) {
            String code = r.failureCode();
            return fail(id, code, friendly(code));
        }
        // Still in progress: remember what pawaPay says and the page to continue on, if it gave one.
        String url = d.path("authorizationUrl").asText("");
        tx.executeWithoutResult(s -> payments.findById(id).ifPresent(q -> {
            if (AbroadPayment.PENDING.equals(q.getStatus())) {
                if (!st.isBlank()) q.setDepositStatus(st.length() > 24 ? st.substring(0, 24) : st);
                if (!url.isBlank() && url.startsWith("https://")) q.setAuthUrl(url);
                payments.save(q);   // also refreshes updated_at, so the scheduler spreads its checks
            }
        }));
        return payments.findById(id).orElse(p);
    }

    private AbroadPayment complete(UUID id, String providerTxn) {
        final long[] credited = {0L};
        final UUID[] owner = {null};
        final String[] who = {null};
        final String[] sent = {null};
        Boolean done = tx.execute(s -> {
            AbroadPayment q = payments.findByIdForUpdate(id).orElse(null);
            if (q == null || !AbroadPayment.PENDING.equals(q.getStatus())) return false;
            wallet.creditFromAbroad(q.getUserId(), q.getId(), q.getReceiveMinor(), "From " + q.getSenderName() + " abroad");
            q.setStatus(AbroadPayment.COMPLETED);
            q.setDepositStatus("COMPLETED");
            if (providerTxn != null && !providerTxn.isBlank()) q.setProviderTxnId(providerTxn.length() > 100 ? providerTxn.substring(0, 100) : providerTxn);
            q.setCompletedAt(Instant.now());
            payments.save(q);
            credited[0] = q.getReceiveMinor();
            owner[0] = q.getUserId();
            who[0] = q.getSenderName();
            sent[0] = q.getSendCurrency() + " " + q.getSendAmount().toPlainString();
            return true;
        });
        if (Boolean.TRUE.equals(done)) {
            log.info("Abroad payment {} completed: {} minor units credited to user {}", id, credited[0], owner[0]);
            wallet.notifyReceivedAbroad(owner[0], credited[0], who[0], sent[0]);
        }
        return payments.findById(id).orElse(null);
    }

    private AbroadPayment fail(UUID id, String code, String message) {
        return mark(id, AbroadPayment.FAILED, code, message, "FAILED");
    }

    private AbroadPayment mark(UUID id, String status, String code, String message, String depositStatus) {
        tx.executeWithoutResult(s -> payments.findByIdForUpdate(id).ifPresent(q -> {
            if (AbroadPayment.PENDING.equals(q.getStatus())) {
                q.setStatus(status);
                q.setDepositStatus(depositStatus);
                q.setFailureCode(code == null || code.isBlank() ? null : (code.length() > 64 ? code.substring(0, 64) : code));
                q.setFailureMessage(message == null ? null : (message.length() > 500 ? message.substring(0, 500) : message));
                if (AbroadPayment.FAILED.equals(status)) q.setCompletedAt(Instant.now());
                payments.save(q);
            }
        }));
        return payments.findById(id).orElse(null);
    }

    private static BigDecimal number(JsonNode n) {
        if (n == null || n.isMissingNode() || n.isNull()) return null;
        try {
            return new BigDecimal(n.asText("").trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
