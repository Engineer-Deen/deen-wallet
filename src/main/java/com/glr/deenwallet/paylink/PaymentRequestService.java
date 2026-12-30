package com.glr.deenwallet.paylink;


import com.glr.deenwallet.safety.MoneySafetyService;

import com.glr.deenwallet.transaction.BusinessDepositPayment;
import com.glr.deenwallet.transaction.ConversionFee;
import com.glr.deenwallet.transaction.PaymentLinkPayment;
import com.glr.deenwallet.transaction.TooManyRequestsException;
import com.glr.deenwallet.transaction.Transaction;
import com.glr.deenwallet.transaction.TransactionService;
import com.glr.deenwallet.user.User;
import com.glr.deenwallet.user.UserRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Payment links. A customer creates a link (fixed amount or "any amount", one-time or reusable) and shares it.
 * Anyone with the link can pay it with mobile money without an account: they enter their number, dial a one-time
 * USSD code, and the money is sent to the account the link owner chose. Every payment is a normal transaction
 * (see TransactionService.initiateForPaymentLink), so the existing safety checks, payout handling, refunds and
 * admin tools all apply to it.
 *
 * Payment limits follow the link owner's KYC limit. Optional env settings: PAY_LINK_BASE_URL, USSD_DIAL_CODE,
 * CARD_PAYMENTS_ENABLED. Amounts are in minor units (100 = SLE 1.00).
 */
@Service
public class PaymentRequestService {

    private static final Logger log = LoggerFactory.getLogger(PaymentRequestService.class);

    /** How a guest pays: "momo" (any Orange Money / Africell Money number) or "card". m17 / m18 are what older cached pages still send. */
    private static final Pattern PAY_METHOD = Pattern.compile("^(momo|m1[78])$");
    private static final String SLUG_CHARS = "abcdefghjkmnpqrstuvwxyz23456789";
    private static final int MAX_ACTIVE_LINKS = 20;
    private static final SecureRandom RANDOM = new SecureRandom();

    /** The status shown to people: closed / expired / paid (one-time link that was paid) / active. */
    private static final String EFFECTIVE_STATUS =
            "CASE WHEN r.status = 'CLOSED' THEN 'CLOSED' "
                    + "WHEN r.expires_at IS NOT NULL AND r.expires_at < now() THEN 'EXPIRED' "
                    + "WHEN NOT r.reusable AND EXISTS (SELECT 1 FROM transactions x WHERE x.payment_request_id = r.id AND x.status = 'COMPLETED') THEN 'PAID' "
                    + "ELSE 'ACTIVE' END";

    private static final String COLUMNS =
            "r.id, r.owner_user_id, r.slug, r.title, r.note, r.amount_value, r.reusable, r.dest_type, r.dest_provider_id, "
                    + "r.dest_account, r.dest_holder_name, r.dest_bank_name, " + EFFECTIVE_STATUS + ", "
                    + "CAST(EXTRACT(EPOCH FROM r.expires_at) * 1000 AS bigint), CAST(EXTRACT(EPOCH FROM r.created_at) * 1000 AS bigint), "
                    + "(SELECT COUNT(*) FROM transactions t WHERE t.payment_request_id = r.id AND t.status = 'COMPLETED'), "
                    + "(SELECT COALESCE(SUM(t.amount_value), 0) FROM transactions t WHERE t.payment_request_id = r.id AND t.status = 'COMPLETED'), "
                    + "(SELECT COUNT(*) FROM transactions t WHERE t.payment_request_id = r.id AND t.status IN ('PAID_IN', 'PAYING_OUT', 'PAYOUT_FAILED')), r.short_code";

    private final TransactionService transactions;
    private final UserRepository users;

    private final MoneySafetyService safety;
    private final TransactionTemplate tx;
    private final com.glr.deenwallet.kyc.KycLimitService kyc;
    private final com.glr.deenwallet.userwallet.UserWalletService userWallet;
    private final BusinessWalletPayService walletPay;
    private final com.glr.deenwallet.agent.BusinessDepositService businessDeposits;

    @PersistenceContext
    private EntityManager em;

    /** Shareable links look like https://pay.deenwallapp.com/76dk5jzy (PAY_LINK_BASE_URL). Old /p/ links on the app address keep working. */
    @Value("${PAY_LINK_BASE_URL:https://pay.deenwallapp.com}")
    private String payLinkBase;

    /** Card payments on payment links. On by default; CARD_PAYMENTS_ENABLED=false in the env file switches them off. */
    @Value("${CARD_PAYMENTS_ENABLED:true}")
    private boolean cardEnabled;

    private final Map<String, Deque<Long>> starts = new ConcurrentHashMap<>();

    public PaymentRequestService(TransactionService transactions, UserRepository users,
                                 MoneySafetyService safety, TransactionTemplate tx,
                                 com.glr.deenwallet.kyc.KycLimitService kyc,
                                 com.glr.deenwallet.userwallet.UserWalletService userWallet,
                                 BusinessWalletPayService walletPay,
                                 @org.springframework.context.annotation.Lazy com.glr.deenwallet.agent.BusinessDepositService businessDeposits) {
        this.businessDeposits = businessDeposits;
        this.walletPay = walletPay;
        this.kyc = kyc;
        this.userWallet = userWallet;
        this.transactions = transactions;
        this.users = users;

        this.safety = safety;
        this.tx = tx;
    }


    public Map<String, Object> create(UUID ownerId, CreateRequest r) {
        safety.requireOpenForCustomers();
        if (!"WALLET".equalsIgnoreCase(r.getDestType())) throw new IllegalArgumentException("Payment links pay into your DeenWallet balance only.");
        User owner = users.findById(ownerId).orElseThrow(() -> new IllegalArgumentException("User not found"));
        if (!owner.isActive() || owner.isLocked()) throw new IllegalStateException("Your account is not available right now. Please contact support.");
        if (!owner.isEmailVerified()) throw new IllegalStateException("Please verify your email first.");

        String title = clean(r.getTitle(), 80);
        if (title.isEmpty()) throw new IllegalArgumentException("Give your payment link a title, for example \"Rent\" or \"Order 12\".");
        String note = clean(r.getNote(), 300);

        Long amountMinor = null;
        if (r.getAmount() != null) {
            BigDecimal a = r.getAmount();
            if (a.compareTo(BigDecimal.ONE) < 0 || a.scale() > 2) {
                throw new IllegalArgumentException("The amount must be at least 1.00 and have at most 2 decimal places.");
            }
            amountMinor = a.movePointRight(2).longValueExact();
        }
        int days = r.getExpiresInDays() == null ? 0 : r.getExpiresInDays();
        if (days != 0 && days != 1 && days != 7 && days != 30) throw new IllegalArgumentException("Choose how long the link should stay open.");
        boolean reusable = Boolean.TRUE.equals(r.getReusable());

        long active = count("SELECT COUNT(*) FROM payment_requests r WHERE r.owner_user_id = :o AND ((r.dest_type = 'WALLET') = :w) AND "
                + EFFECTIVE_STATUS + " = 'ACTIVE'", "o", ownerId, "w", "WALLET".equalsIgnoreCase(r.getDestType()));
        if (active >= MAX_ACTIVE_LINKS) throw new IllegalStateException("You have " + MAX_ACTIVE_LINKS + " active payment links. Close one you no longer need first.");

        if (amountMinor != null) {
            long cap = ownerDailyLimit(ownerId, false);
            if (amountMinor > cap) {
                throw new IllegalArgumentException("The amount is above your daily limit of SLE " + money(cap) + "."
                        + (kyc.isVerified(ownerId) ? "" : " Verify your identity under \"Verify your KYC\" to raise it."));
            }
        }
        // Paid straight into the owner's DeenWallet balance. Same rule as the wallet itself: verified (KYC) customers only.
        if (!userWallet.canSpend()) throw new IllegalStateException("Getting paid into your DeenWallet balance is not available right now.");
        if (!kyc.isVerified(ownerId)) {
            throw new IllegalStateException("Your DeenWallet is only for users who have completed KYC identity verification. Verify your identity first.");
        }
        final String destProvider = "WALLET";
        final String destAccount = "WALLET";
        final String holder = clean(owner.getFullName(), 200);
        if (holder.isEmpty()) throw new IllegalStateException("Your account name is missing. Please contact support.");

        final UUID id = UUID.randomUUID();
        final String slug = newSlug(); final String fShort = newShortCode();
        final Long fAmount = amountMinor;
        final String fNote = note.isEmpty() ? null : note;
        final String fTitle = title;
        final String fDestProvider = destProvider;
        final String fDestAccount = destAccount;
        final String fHolder = holder;

        final boolean fReusable = reusable;
        final int fDays = days;
        final String amountSql = fAmount == null ? "NULL" : ":a";
        final String noteSql = fNote == null ? "NULL" : ":n";

        final String expiresSql = fDays > 0 ? "now() + interval '" + fDays + " days'" : "NULL";   // fDays is 1, 7 or 30 here
        tx.executeWithoutResult(st -> {
            jakarta.persistence.Query q = em.createNativeQuery(
                    "INSERT INTO payment_requests (id, owner_user_id, slug, title, note, amount_value, reusable, dest_type, dest_provider_id, "
                            + "dest_account, dest_holder_name, status, expires_at, short_code) "
                            + "VALUES (:id, :o, :s, :t, " + noteSql + ", " + amountSql + ", :ru, :dt, :dp, :da, :dh, 'ACTIVE', " + expiresSql + ", :sc)");
            q.setParameter("id", id).setParameter("o", ownerId).setParameter("s", slug).setParameter("sc", fShort).setParameter("t", fTitle)
                    .setParameter("ru", fReusable).setParameter("dt", "WALLET").setParameter("dp", fDestProvider)
                    .setParameter("da", fDestAccount).setParameter("dh", fHolder);
            if (fAmount != null) q.setParameter("a", fAmount);
            if (fNote != null) q.setParameter("n", fNote);

            q.executeUpdate();
        });
        log.info("Payment link {} created by {}", slug, ownerId);
        return ownerView(loadOne("r.id = :v", id, ownerId));
    }

    /** The owner's payment links (they all pay into the DeenWallet balance). */
    public List<Map<String, Object>> list(UUID ownerId) {
        List<Map<String, Object>> out = new ArrayList<>();
        @SuppressWarnings("unchecked")
        List<Object[]> rows = em.createNativeQuery("SELECT " + COLUMNS + " FROM payment_requests r WHERE r.owner_user_id = :o "
                + "AND r.dest_type = 'WALLET' ORDER BY r.created_at DESC LIMIT 50")
                .setParameter("o", ownerId).getResultList();
        for (Object[] row : rows) out.add(ownerView(row));
        return out;
    }

    public Map<String, Object> detail(UUID ownerId, UUID id) {
        Object[] row = loadOne("r.id = :v", id, ownerId);
        Map<String, Object> view = ownerView(row);
        List<Map<String, Object>> payments = new ArrayList<>();
        @SuppressWarnings("unchecked")
        List<Object[]> rows = em.createNativeQuery(
                "SELECT t.id, t.transaction_code, t.amount_value, t.status, t.payer_name, t.source_phone, CAST(EXTRACT(EPOCH FROM t.created_at) * 1000 AS bigint) "
                        + "FROM transactions t WHERE t.payment_request_id = :id "
                        + "AND NOT (t.status IN ('CANCELED', 'FAILED') AND t.paid_in_at IS NULL) "
                        + "AND NOT (t.status = 'AWAITING_PAYMENT' AND t.created_at < now() - interval '15 minutes') "
                        + "ORDER BY t.created_at DESC LIMIT 50").setParameter("id", id).getResultList();
        for (Object[] x : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", String.valueOf(x[0]));
            m.put("reference", x[1]);
            m.put("amountMinor", ((Number) x[2]).longValue());
            m.put("state", ownerState(String.valueOf(x[3])));
            m.put("payerName", x[4]);
            m.put("payerPhone", TransactionService.isPayerUnknown(String.valueOf(x[5])) ? null : maskPhone(String.valueOf(x[5])));
            m.put("createdAt", ((Number) x[6]).longValue());
            payments.add(m);
        }
        view.put("payments", payments);
        return view;
    }

    public Map<String, Object> close(UUID ownerId, UUID id) {
        loadOne("r.id = :v", id, ownerId);   // must exist and belong to the owner
        tx.executeWithoutResult(st -> em.createNativeQuery(
                "UPDATE payment_requests SET status = 'CLOSED', closed_at = now(), updated_at = now() WHERE id = :id AND owner_user_id = :o AND status = 'ACTIVE'")
                .setParameter("id", id).setParameter("o", ownerId).executeUpdate());
        return ownerView(loadOne("r.id = :v", id, ownerId));
    }


    public Map<String, Object> publicView(String slug) {
        Object[] row = loadBySlug(slug);
        String status = String.valueOf(row[12]);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("slug", row[2]);
        m.put("title", row[3]);
        m.put("note", row[4]);
        m.put("status", status);
        m.put("payeeName", row[10]);
        m.put("payeeAccount", "BANK".equals(row[7]) ? maskAccount(String.valueOf(row[9])) : ("WALLET".equals(row[7]) || "BUSINESS".equals(row[7])) ? "" : maskPhone(String.valueOf(row[9])));
        m.put("payeeBank", row[11]);
        m.put("payeeType", "BUSINESS".equals(row[7]) ? "WALLET" : row[7]);   // the payment page shows a business as a DeenWallet account
        m.put("payeePhoto", "BUSINESS".equals(row[7]) ? null : ownerPhoto(row[1]));
        m.put("cardEnabled", cardEnabled);
        m.put("deenEnabled", "BUSINESS".equals(row[7]));
        m.put("feeDeenParts", java.util.List.of(com.glr.deenwallet.settings.PlatformSettings.get(com.glr.deenwallet.settings.PlatformSettings.WALLET_PAYOUT).toPlainString()));
        // The fee parts in percent, so the page adds them up the same way the server does (each part is rounded on its own).
        m.put("feeMobileParts", "BUSINESS".equals(row[7]) ? java.util.List.of(java.math.BigDecimal.valueOf(businessCustomerFee(row[0])[0], 2).stripTrailingZeros().toPlainString()) : java.util.List.of(com.glr.deenwallet.settings.PlatformSettings.get(com.glr.deenwallet.settings.PlatformSettings.LINK_PART).toPlainString(), com.glr.deenwallet.settings.PlatformSettings.get(com.glr.deenwallet.settings.PlatformSettings.LINK_PART).toPlainString()));
        m.put("feeCardParts", "BUSINESS".equals(row[7]) ? java.util.List.of(java.math.BigDecimal.valueOf(businessCustomerFee(row[0])[2], 2).stripTrailingZeros().toPlainString()) : java.util.List.of(com.glr.deenwallet.settings.PlatformSettings.get(com.glr.deenwallet.settings.PlatformSettings.TRANSFER_COLLECT).toPlainString(), com.glr.deenwallet.settings.PlatformSettings.get(com.glr.deenwallet.settings.PlatformSettings.TRANSFER_OWN).toPlainString(), com.glr.deenwallet.settings.PlatformSettings.get(com.glr.deenwallet.settings.PlatformSettings.TRANSFER_PAYOUT).toPlainString()));
        // Card payments on a link are only for owners whose KYC identity verification was approved.
        m.put("cardOwnerVerified", !cardEnabled || "BUSINESS".equals(row[7]) || kyc.isVerified(UUID.fromString(String.valueOf(row[1]))));
        m.put("shortCode", row.length > 18 ? row[18] : null);
        m.put("ussdDial", ussdDial == null ? "" : ussdDial.trim());
        m.put("ussdDialFull", dialFull(row.length > 18 ? row[18] : null));
        if (row[5] != null) {
            long amount = ((Number) row[5]).longValue();
            ConversionFee fee = "BUSINESS".equals(row[7]) ? new ConversionFee(amount, businessCustomerFee(row[0])[1], 0L, 0L, 0L, amount + businessCustomerFee(row[0])[1]) : ConversionFee.linkMobile(amount, "WALLET".equals(row[7]));   // the customer of a partner deposit pays the fee saved with it; USSD / mobile money (link fee parts)
            ConversionFee cardFee = "BUSINESS".equals(row[7]) ? new ConversionFee(amount, businessCustomerFee(row[0])[3], 0L, 0L, 0L, amount + businessCustomerFee(row[0])[3]) : ConversionFee.calculate(amount);                          // card (transfer fee parts)
            m.put("amountMinor", amount);
            m.put("feeMinor", fee.feeValue());
            m.put("totalMinor", fee.totalChargedValue());
            m.put("cardFeeMinor", cardFee.feeValue());
            m.put("cardTotalMinor", cardFee.totalChargedValue());
        } else {
            m.put("amountMinor", null);
        }
        m.put("maxMinor", "BUSINESS".equals(row[7]) ? (row[5] != null ? ((Number) row[5]).longValue() : businessDailyLimit(row[1])) : ownerDailyLimit(UUID.fromString(String.valueOf(row[1])), "BANK".equals(row[7])));
        m.put("customerName", "BUSINESS".equals(row[7]) ? depositCustomerName(row[0]) : null);   // already given by the business: the page does not ask for it again
        m.put("reusable", row[6]);
        m.put("providers", List.of(
                Map.of("id", "m17", "name", "Orange Money"),
                Map.of("id", "m18", "name", "Africell Money")));
        return m;
    }

    public Map<String, Object> startPayment(String slug, String ip, StartRequest b) {
        limitStarts(ip);
        safety.requireOpenForCustomers();
        Object[] row = loadBySlug(slug);
        String status = String.valueOf(row[12]);
        if (!"ACTIVE".equals(status)) throw new IllegalStateException(inactiveMessage(status));
        UUID requestId = UUID.fromString(String.valueOf(row[0]));
        UUID ownerId = UUID.fromString(String.valueOf(row[1]));
        User owner = users.findById(ownerId).orElse(null);
        final boolean business = "BUSINESS".equals(row[7]);
        if (owner == null || !owner.isActive() || owner.isLocked() || (!business && !owner.isEmailVerified())) {
            throw new IllegalStateException("This payment link cannot take payments right now.");
        }

        if (business && Boolean.TRUE.equals(row[6])) {
            // A "Get paid" link of a business: this payment gets its own one-time page and deposit, then goes on as a normal partner deposit.
            BigDecimal pa = row[5] != null ? BigDecimal.valueOf(((Number) row[5]).longValue(), 2) : b.getAmount();
            if (pa == null || pa.compareTo(BigDecimal.ONE) < 0 || pa.scale() > 2) {
                throw new IllegalArgumentException("Enter an amount of at least 1.00 (up to 2 decimal places).");
            }
            Map<String, Object> dep;
            try {
                dep = businessDeposits.createForLink(ownerId, requestId, pa, row[3] == null ? "" : String.valueOf(row[3]), clean(b.getPayerName(), 40));
            } catch (com.glr.deenwallet.agent.BusinessDepositService.ApiException e) {
                throw new IllegalStateException(e.getMessage());
            }
            String childUrl = String.valueOf(dep.get("payUrl"));
            b.setAmount(null);
            return startPayment(childUrl.substring(childUrl.lastIndexOf('/') + 1), ip, b);
        }

        long minor;
        if (row[5] != null) {
            minor = ((Number) row[5]).longValue();
        } else {
            BigDecimal a = b.getAmount();
            if (a == null || a.compareTo(BigDecimal.ONE) < 0 || a.scale() > 2) {
                throw new IllegalArgumentException("Enter an amount of at least 1.00 (up to 2 decimal places).");
            }
            minor = a.movePointRight(2).longValueExact();
        }
        long cap = business ? minor : ownerDailyLimit(ownerId, "BANK".equals(row[7]));
        if (minor > cap) throw new IllegalArgumentException("The most you can pay on this payment link is SLE " + money(cap) + ".");

        String providerId = b.getProviderId() == null ? "" : b.getProviderId().trim();
        final boolean card = "card".equals(providerId);
        final boolean deen = "deen".equals(providerId);
        // Nobody is asked for a number: the code can be dialled from any Orange Money or Africell Money number and the provider asks for it.
        // `phone` is only the key of this guest's browser (it keeps a repeat tap and two different guests apart); the real number is saved
        // when the provider reports the payment.
        String phone = TransactionService.payerKey(ip, b.getDeviceKey());
        final boolean toWallet = "WALLET".equals(row[7]);
        if (toWallet && (!userWallet.canSpend() || !kyc.isVerified(ownerId))) throw new IllegalStateException("This payment link cannot take payments right now.");
        if (business && !userWallet.canSpend()) throw new IllegalStateException("This payment is not available right now.");
        final long[] charges = business ? businessCharges(requestId, card ? "card" : deen ? "deen" : "momo") : new long[] {0L, 0L, 0L};

        if (card) {
            if (!cardEnabled) throw new IllegalStateException("Card payments are coming soon. Please pay with Orange Money or Africell Money.");
            if (!business && !kyc.isVerified(ownerId)) {
                throw new IllegalStateException("This option is not active for this user. Please contact the person who sent you this link so they can be verified.");
            }
            phone = TransactionService.CARD_MARKER;
        } else if (deen) {
            if (!business) throw new IllegalStateException("Paying from a DeenWallet account is not available for this payment.");
            if (b.getAccount() == null || b.getAccount().length() < 8) throw new IllegalArgumentException("Enter your DeenWallet account number or phone number.");
            phone = TransactionService.DEEN_MARKER;
        } else {
            if (!PAY_METHOD.matcher(providerId).matches()) throw new IllegalArgumentException("Choose mobile money or card.");
        }
        String payerName = clean(b.getPayerName(), 40);
        if (business) {
            String given = depositCustomerName(requestId);
            if (given != null && !given.isBlank()) payerName = clean(given, 40);   // the name sent with the deposit is the identity of this payment
        }

        // No separate per-payer cap: the owner's KYC daily limit applies, checked when the payment starts.
        if (!Boolean.TRUE.equals(row[6])) {
            long busy = count("SELECT COUNT(*) FROM transactions t WHERE t.payment_request_id = :r AND (t.status IN ('PAID_IN', 'PAYING_OUT', 'COMPLETED') "
                    + "OR (t.status = 'AWAITING_PAYMENT' AND t.created_at > now() - interval '15 minutes' AND t.source_phone <> :p))", "r", requestId, "p", phone);
            if (busy > 0) throw new IllegalStateException("Someone is already paying this link. If it fails, you can try again in a few minutes.");
        }

        boolean bank = "BANK".equals(row[7]);
        PaymentLinkPayment linkPayment = new PaymentLinkPayment(
                ownerId, requestId, bank, String.valueOf(row[8]), String.valueOf(row[9]), String.valueOf(row[10]),
                row[11] == null ? null : String.valueOf(row[11]), minor, card ? providerId : TransactionService.PAYER_UNKNOWN_PROVIDER, phone, payerName.isEmpty() ? null : payerName, toWallet);
        Transaction t;
        String redirectUrl = null;
        if (card) {
            String sessionName = row[3] == null || String.valueOf(row[3]).isBlank() ? "Payment to " + row[10] : String.valueOf(row[3]);
            if (sessionName.length() > 140) sessionName = sessionName.substring(0, 140);
            final String back = payLinkBase.replaceAll("/+$", "") + "/" + row[2];
            TransactionService.CardStart started = business
                    ? transactions.initiateCardForBusinessDeposit(new BusinessDepositPayment(ownerId, requestId, minor, charges[0], charges[1], charges[2], String.valueOf(row[10]), phone,
                            payerName.isEmpty() ? null : payerName), back, sessionName)
                    : transactions.initiateCardForPaymentLink(linkPayment, back, sessionName);
            t = started.transaction();
            redirectUrl = started.redirectUrl();
        } else if (business && deen) {
            t = walletPay.start(new BusinessDepositPayment(
                    ownerId, requestId, minor, charges[0], charges[1], 0L, String.valueOf(row[10]), phone, payerName.isEmpty() ? null : payerName), b.getAccount());
        } else if (business) {
            t = transactions.initiateForBusinessDeposit(new BusinessDepositPayment(
                    ownerId, requestId, minor, charges[0], charges[1], charges[2], String.valueOf(row[10]), phone, payerName.isEmpty() ? null : payerName));
        } else {
            t = transactions.initiateForPaymentLink(linkPayment);
        }

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("paymentId", t.getId().toString());
        m.put("reference", t.getTransactionCode());
        m.put("ussdCode", t.getMonimeUssdCode());
        m.put("redirectUrl", redirectUrl);
        m.put("deen", deen);
        m.put("amountMinor", t.getAmountValue());
        m.put("feeMinor", t.getFeeValue());
        m.put("totalMinor", t.getTotalChargedValue());
        long ageSeconds = Math.max(0, Duration.between(t.getCreatedAt(), Instant.now()).getSeconds());
        m.put("expiresInSeconds", Math.max(0, 600 - ageSeconds));
        m.put("payeeName", row[10]);
        return m;
    }

    /** The payment page checks whose DeenWallet account a number is, before the request is sent. */
    public Map<String, Object> deenLookup(String slug, String ip, String account) {
        limitStarts(ip);
        Object[] row = loadBySlug(slug);
        if (!"BUSINESS".equals(row[7]) || !"ACTIVE".equals(String.valueOf(row[12]))) throw new IllegalStateException("This payment is not available right now.");
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", walletPay.lookup(account));
        return m;
    }

    public Map<String, Object> publicStatus(String slug, UUID paymentId) {
        @SuppressWarnings("unchecked")
        List<Object[]> rows = em.createNativeQuery(
                "SELECT t.status, t.transaction_code, t.amount_value, t.total_charged_value, CAST(EXTRACT(EPOCH FROM t.created_at) * 1000 AS bigint), "
                        + "CAST(EXTRACT(EPOCH FROM t.updated_at) * 1000 AS bigint), r.dest_holder_name, r.dest_type, t.source_phone "
                        + "FROM transactions t JOIN payment_requests r ON r.id = t.payment_request_id "
                        + "WHERE t.id = :id AND (r.slug = :s OR r.parent_id = (SELECT p0.id FROM payment_requests p0 WHERE p0.slug = :s))").setParameter("id", paymentId).setParameter("s", slug == null ? "" : slug).getResultList();
        if (rows.isEmpty()) throw new IllegalArgumentException("Payment not found.");
        Object[] x = rows.get(0);
        transactions.nudgeLinkPayment(paymentId);
        walletPay.expireDue(paymentId);
        final boolean toWallet = "WALLET".equals(String.valueOf(x[7]));
        String s = String.valueOf(x[0]);
        String phase;
        String message;
        switch (s) {
            case "AWAITING_PAYMENT":
                phase = "waiting";
                message = "DEEN".equals(String.valueOf(x[8])) ? "Waiting for you to confirm in your DeenWallet app." : "Waiting for your payment. Dial the code on your phone.";
                break;
            case "PAID_IN":
            case "PAYING_OUT":
                phase = "sending";
                message = "Payment received. Sending the money now.";
                break;
            case "COMPLETED":
                phase = "done";
                message = "BUSINESS".equals(String.valueOf(x[7])) ? "Done. Your payment was received." : toWallet ? "Done. The money was added to their DeenWallet balance." : "Done. The money has been sent.";
                break;
            case "PAYOUT_FAILED":
                phase = "delayed";
                message = "Your payment was received, but the delivery is delayed. Your money is safe. Quote the reference to support if it takes long.";
                break;
            case "REFUND_PENDING":
            case "REFUNDED":
            case "NEEDS_REVIEW":
                phase = "refund";
                message = "This payment could not be delivered, so your money is being returned to you.";
                break;
            case "CANCELED":
                phase = "failed";
                message = "This payment was declined or timed out. No money was taken.";
                break;
            default:
                phase = "failed";
                message = "This payment was not completed. If money left your account, contact support with the reference.";
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("phase", phase);
        m.put("message", message);
        m.put("reference", x[1]);
        m.put("amountMinor", ((Number) x[2]).longValue());
        m.put("totalMinor", ((Number) x[3]).longValue());
        m.put("createdAt", ((Number) x[4]).longValue());
        m.put("updatedAt", ((Number) x[5]).longValue());
        m.put("payeeName", x[6]);
        return m;
    }


    /** The code a payer dials for the USSD flow, e.g. *715*1234#. Set USSD_DIAL_CODE in the env file; empty hides the USSD hints. */
    @Value("${USSD_DIAL_CODE:}")
    private String ussdDial = "";

    /** The one string a payer dials: the flow code plus the link number, e.g. *715*2077842*572135#. Empty when no dial code is set. */
    private String dialFull(Object shortCode) {
        String d = ussdDial == null ? "" : ussdDial.trim();
        if (shortCode == null || !d.endsWith("#") || d.length() < 3) return "";
        return d.substring(0, d.length() - 1) + "*" + shortCode + "#";
    }

    private Map<String, Object> ownerView(Object[] row) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", String.valueOf(row[0]));
        m.put("slug", row[2]);
        m.put("link", payLinkBase.replaceAll("/+$", "") + "/" + row[2]);
        m.put("title", row[3]);
        m.put("note", row[4]);
        m.put("amountMinor", row[5] == null ? null : ((Number) row[5]).longValue());
        m.put("reusable", row[6]);
        m.put("destType", row[7]);
        m.put("destProviderId", row[8]);
        m.put("destAccount", "BANK".equals(row[7]) ? maskAccount(String.valueOf(row[9])) : "WALLET".equals(row[7]) ? "DeenWallet balance" : maskPhone(String.valueOf(row[9])));
        m.put("destHolderName", row[10]);
        m.put("destBankName", row[11]);
        m.put("status", row[12]);
        m.put("expiresAt", row[13] == null ? null : ((Number) row[13]).longValue());
        m.put("createdAt", ((Number) row[14]).longValue());
        m.put("paidCount", ((Number) row[15]).longValue());
        m.put("receivedMinor", ((Number) row[16]).longValue());
        m.put("inProgress", ((Number) row[17]).longValue());
        m.put("shortCode", row.length > 18 ? row[18] : null);
        m.put("ussdDial", ussdDial == null ? "" : ussdDial.trim());
        m.put("ussdDialFull", dialFull(row.length > 18 ? row[18] : null));
        return m;
    }

    private Object[] loadOne(String where, UUID value, UUID ownerId) {
        @SuppressWarnings("unchecked")
        List<Object[]> rows = em.createNativeQuery("SELECT " + COLUMNS + " FROM payment_requests r WHERE " + where + " AND r.owner_user_id = :o")
                .setParameter("v", value).setParameter("o", ownerId).getResultList();
        if (rows.isEmpty()) throw new IllegalArgumentException("Payment link not found.");
        return rows.get(0);
    }

    /** The link owner's profile photo as a data URL, or null when none is set (the page then shows initials). */
    private String ownerPhoto(Object ownerId) {
        try {
            @SuppressWarnings("unchecked")
            List<Object> rows = em.createNativeQuery("SELECT content FROM user_photos WHERE user_id = :u")
                    .setParameter("u", UUID.fromString(String.valueOf(ownerId))).getResultList();
            if (rows.isEmpty() || !(rows.get(0) instanceof byte[] b) || b.length == 0) return null;
            return "data:image/jpeg;base64," + java.util.Base64.getEncoder().encodeToString(b);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static final String LINK_SQL = "SELECT r.id, r.slug, r.title, r.amount_value, r.status, CAST(EXTRACT(EPOCH FROM r.created_at) * 1000 AS bigint), "
            + "(SELECT COUNT(*) FROM business_deposits d JOIN payment_requests c ON c.id = d.payment_request_id WHERE c.parent_id = r.id AND d.status = 'COMPLETED'), "
            + "(SELECT COALESCE(SUM(d.amount_minor), 0) FROM business_deposits d JOIN payment_requests c ON c.id = d.payment_request_id WHERE c.parent_id = r.id AND d.status = 'COMPLETED'), "
            + "r.dest_holder_name FROM payment_requests r WHERE r.owner_user_id = :o AND r.dest_type = 'BUSINESS' AND r.reusable AND r.parent_id IS NULL ";

    private Map<String, Object> linkRow(Object[] r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", String.valueOf(r[0]));
        m.put("link", payUrl(String.valueOf(r[1])));
        m.put("title", r[2]);
        m.put("amountMinor", r[3] == null ? null : ((Number) r[3]).longValue());
        m.put("status", r[4]);
        m.put("createdAt", ((Number) r[5]).longValue());
        m.put("paidCount", ((Number) r[6]).longValue());
        m.put("receivedMinor", ((Number) r[7]).longValue());
        m.put("businessName", r[8]);
        return m;
    }

    /** The business's active "Get paid" links. */
    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> businessLinks(UUID ownerId) {
        List<Object[]> rows = em.createNativeQuery(LINK_SQL + "AND r.status = 'ACTIVE' ORDER BY r.created_at DESC LIMIT 30").setParameter("o", ownerId).getResultList();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object[] r : rows) out.add(linkRow(r));
        return out;
    }

    /** Makes a "Get paid" link: one reusable payment page, with a fixed amount or the customer's own. */
    @SuppressWarnings("unchecked")
    public Map<String, Object> createBusinessLink(UUID ownerId, String title, BigDecimal amount) {
        List<Object[]> acct = em.createNativeQuery("SELECT status, business_name, daily_limit_minor FROM business_accounts WHERE user_id = :u").setParameter("u", ownerId).getResultList();
        if (acct.isEmpty() || !"APPROVED".equals(String.valueOf(acct.get(0)[0]))) throw new IllegalStateException("Your business account is not active.");
        final String business = String.valueOf(acct.get(0)[1]);
        long limit = ((Number) acct.get(0)[2]).longValue();
        if (limit <= 0) throw new IllegalStateException("Your daily limit is not set yet. Please contact support.");
        Long amountMinor = null;
        if (amount != null) {
            if (amount.compareTo(BigDecimal.ONE) < 0 || amount.stripTrailingZeros().scale() > 2) throw new IllegalArgumentException("The amount must be at least 1.00 and have at most 2 decimal places.");
            amountMinor = amount.movePointRight(2).setScale(0, java.math.RoundingMode.UNNECESSARY).longValueExact();
            if (amountMinor > limit) throw new IllegalArgumentException("The amount is above your daily limit of SLE " + money(limit) + ".");
        }
        long active = count("SELECT COUNT(*) FROM payment_requests r WHERE r.owner_user_id = :o AND r.dest_type = 'BUSINESS' AND r.reusable AND r.parent_id IS NULL AND r.status = 'ACTIVE'", "o", ownerId);
        if (active >= MAX_ACTIVE_LINKS) throw new IllegalStateException("You have " + MAX_ACTIVE_LINKS + " active payment links. Close one you no longer need first.");
        String t = clean(title, 80);
        final String fTitle = t.isEmpty() ? "Payment to " + business : t;
        final UUID id = UUID.randomUUID();
        final String slug = newSlug();
        final String shortCode = newShortCode();
        final Long fAmount = amountMinor;
        final String amountSql = fAmount == null ? "NULL" : ":a";
        tx.executeWithoutResult(st -> {
            jakarta.persistence.Query q = em.createNativeQuery("INSERT INTO payment_requests (id, owner_user_id, slug, title, note, amount_value, reusable, dest_type, dest_provider_id, "
                    + "dest_account, dest_holder_name, status, expires_at, short_code) VALUES (:id, :o, :s, :t, NULL, " + amountSql + ", true, 'BUSINESS', 'BUSINESS', 'BUSINESS', :dh, 'ACTIVE', NULL, :sc)");
            q.setParameter("id", id).setParameter("o", ownerId).setParameter("s", slug).setParameter("sc", shortCode).setParameter("t", fTitle).setParameter("dh", clean(business, 200));
            if (fAmount != null) q.setParameter("a", fAmount);
            q.executeUpdate();
        });
        List<Object[]> made = em.createNativeQuery(LINK_SQL + "AND r.id = :i").setParameter("o", ownerId).setParameter("i", id).getResultList();
        return linkRow(made.get(0));
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> closeBusinessLink(UUID ownerId, UUID id) {
        tx.executeWithoutResult(st -> em.createNativeQuery("UPDATE payment_requests SET status = 'CLOSED', closed_at = now(), updated_at = now() WHERE id = :i AND owner_user_id = :o "
                + "AND dest_type = 'BUSINESS' AND reusable AND parent_id IS NULL AND status = 'ACTIVE'").setParameter("i", id).setParameter("o", ownerId).executeUpdate());
        List<Object[]> rows = em.createNativeQuery(LINK_SQL + "AND r.id = :i").setParameter("o", ownerId).setParameter("i", id).getResultList();
        if (rows.isEmpty()) throw new IllegalArgumentException("Payment link not found.");
        return linkRow(rows.get(0));
    }

    /** A payment page made for a partner deposit. */
    public record BusinessLink(UUID id, String slug) { }

    /** The address a customer opens to pay: the payment page of this slug. */
    public String payUrl(String slug) {
        return payLinkBase.replaceAll("/+$", "") + "/" + slug;
    }

    /**
     * Makes the one-time payment page of a partner deposit (Partner API). Fixed amount, closes after one payment. Joins the caller's database
     * transaction, so the page and the deposit are saved together.
     */
    public BusinessLink createBusinessRequest(UUID businessUserId, String businessName, String title, long amountMinor, int expiresMinutes) {
        final UUID id = UUID.randomUUID();
        final String slug = newSlug();
        final String shortCode = newShortCode();
        em.createNativeQuery("INSERT INTO payment_requests (id, owner_user_id, slug, title, note, amount_value, reusable, dest_type, dest_provider_id, "
                        + "dest_account, dest_holder_name, status, expires_at, short_code) "
                        + "VALUES (:id, :o, :s, :t, NULL, :a, false, 'BUSINESS', 'BUSINESS', 'BUSINESS', :dh, 'ACTIVE', now() + (CAST(:m AS integer) * interval '1 minute'), :sc)")
                .setParameter("id", id).setParameter("o", businessUserId).setParameter("s", slug).setParameter("sc", shortCode)
                .setParameter("t", clean(title, 80)).setParameter("a", amountMinor).setParameter("dh", clean(businessName, 200)).setParameter("m", expiresMinutes)
                .executeUpdate();
        return new BusinessLink(id, slug);
    }

    /**
     * What the customer pays on top, and DeenWallet's own share of it, for an open deposit of this payment page. The rest of the customer fee is the
     * hidden reserve for the provider's payout charge. Fails when the deposit is not open or the business is not approved.
     */
    @SuppressWarnings("unchecked")
    private long[] businessCharges(UUID requestId, String method) {
        List<Object[]> r = em.createNativeQuery("SELECT d.customer_fee_minor, d.reserve_minor, d.fee_minor, d.amount_minor, b.card_fee_bps FROM business_deposits d JOIN business_accounts b ON b.user_id = d.user_id "
                + "WHERE d.payment_request_id = :r AND d.status = 'PENDING' AND b.status = 'APPROVED'").setParameter("r", requestId).getResultList();
        if (r.isEmpty()) throw new IllegalStateException("This payment is not available right now.");
        long customerFee = ((Number) r.get(0)[0]).longValue(), reserve = ((Number) r.get(0)[1]).longValue(), businessFee = ((Number) r.get(0)[2]).longValue();
        long amount = ((Number) r.get(0)[3]).longValue();
        if ("deen".equals(method)) return new long[] {com.glr.deenwallet.agent.BusinessDepositService.payoutCharge(amount), businessFee, 0L};   // 1% on top, all of it kept as the withdrawal reserve
        if ("card".equals(method)) {
            long cardFee = com.glr.deenwallet.agent.BusinessDepositService.feeOf(amount, ((Number) r.get(0)[4]).intValue());
            long provider = Math.min(cardFee, com.glr.deenwallet.agent.BusinessDepositService.feeOf(amount, com.glr.deenwallet.agent.BusinessDepositService.CARD_PROVIDER_BPS));
            long ownTarget = com.glr.deenwallet.agent.BusinessDepositService.feeOf(amount, com.glr.deenwallet.agent.BusinessDepositService.CARD_OWN_BPS);
            long res = Math.min(Math.max(0L, cardFee - provider - ownTarget), com.glr.deenwallet.agent.BusinessDepositService.payoutCharge(amount));   // only a card fee above provider + DeenWallet feeds the reserve
            return new long[] {cardFee, cardFee - provider - res + businessFee, provider};
        }
        return new long[] {customerFee, customerFee - reserve + businessFee, 0L};
    }

    /** What the payment page shows a customer of a partner deposit: mobile money percent and fee, card percent and fee. */
    @SuppressWarnings("unchecked")
    private long[] businessCustomerFee(Object requestId) {
        List<Object[]> r = em.createNativeQuery("SELECT d.customer_fee_bps, d.customer_fee_minor, b.card_fee_bps, d.amount_minor FROM business_deposits d JOIN business_accounts b ON b.user_id = d.user_id "
                + "WHERE d.payment_request_id = :r").setParameter("r", UUID.fromString(String.valueOf(requestId))).getResultList();
        if (r.isEmpty()) {
            // A "Get paid" link has no deposit yet: use the business's own percentages (and the link's amount when it has one).
            List<Object[]> g = em.createNativeQuery("SELECT b.customer_fee_bps, b.card_fee_bps, p.amount_value FROM payment_requests p JOIN business_accounts b ON b.user_id = p.owner_user_id WHERE p.id = :r")
                    .setParameter("r", UUID.fromString(String.valueOf(requestId))).getResultList();
            if (g.isEmpty()) return new long[] {0L, 0L, 0L, 0L};
            long gb = ((Number) g.get(0)[0]).longValue(), gc = ((Number) g.get(0)[1]).longValue();
            long ga = g.get(0)[2] == null ? 0L : ((Number) g.get(0)[2]).longValue();
            return new long[] {gb, com.glr.deenwallet.agent.BusinessDepositService.feeOf(ga, (int) gb), gc, com.glr.deenwallet.agent.BusinessDepositService.feeOf(ga, (int) gc)};
        }
        long cardBps = ((Number) r.get(0)[2]).longValue();
        return new long[] {((Number) r.get(0)[0]).longValue(), ((Number) r.get(0)[1]).longValue(), cardBps,
                com.glr.deenwallet.agent.BusinessDepositService.feeOf(((Number) r.get(0)[3]).longValue(), (int) cardBps)};
    }

    /** The customer name the business sent with this deposit, or null. */
    private String depositCustomerName(Object requestId) {
        @SuppressWarnings("unchecked")
        List<Object> r = em.createNativeQuery("SELECT customer_name FROM business_deposits WHERE payment_request_id = :r").setParameter("r", UUID.fromString(String.valueOf(requestId))).getResultList();
        return r.isEmpty() || r.get(0) == null ? null : String.valueOf(r.get(0));
    }

    private long businessDailyLimit(Object ownerId) {
        @SuppressWarnings("unchecked")
        List<Object> r = em.createNativeQuery("SELECT daily_limit_minor FROM business_accounts WHERE user_id = :u").setParameter("u", UUID.fromString(String.valueOf(ownerId))).getResultList();
        return r.isEmpty() || r.get(0) == null ? 0L : ((Number) r.get(0)).longValue();
    }

    private Object[] loadBySlug(String slug) {
        String s = slug == null ? "" : slug.trim().toLowerCase();
        if (s.length() < 4 || s.length() > 16) throw new IllegalArgumentException("This payment link was not found.");
        @SuppressWarnings("unchecked")
        List<Object[]> rows = em.createNativeQuery("SELECT " + COLUMNS + " FROM payment_requests r WHERE r.slug = :s OR r.short_code = :s")
                .setParameter("s", s).getResultList();
        if (rows.isEmpty()) throw new IllegalArgumentException("This payment link was not found.");
        return rows.get(0);
    }

    private long count(String sql, Object... kv) {
        jakarta.persistence.Query q = em.createNativeQuery(sql);
        for (int i = 0; i + 1 < kv.length; i += 2) q.setParameter(String.valueOf(kv[i]), kv[i + 1]);
        return ((Number) q.getSingleResult()).longValue();
    }

    private String newShortCode() {
        for (int attempt = 0; attempt < 30; attempt++) {
            String c = String.valueOf(100000 + RANDOM.nextInt(900000));
            if (count("SELECT COUNT(*) FROM payment_requests WHERE short_code = :s", "s", c) == 0) return c;
        }
        throw new IllegalStateException("Could not create a payment link right now. Please try again.");
    }

    private String newSlug() {
        for (int attempt = 0; attempt < 12; attempt++) {
            StringBuilder sb = new StringBuilder(8);
            for (int i = 0; i < 8; i++) sb.append(SLUG_CHARS.charAt(RANDOM.nextInt(SLUG_CHARS.length())));
            String s = sb.toString();
            if (count("SELECT COUNT(*) FROM payment_requests WHERE slug = :s", "s", s) == 0) return s;
        }
        throw new IllegalStateException("Could not create a payment link right now. Please try again.");
    }

    /** At most 12 payment starts from one IP in 10 minutes (phones on one mobile network may share an IP, so this is generous). */
    private void limitStarts(String ip) {
        long now = System.currentTimeMillis();
        if (starts.size() > 20000) starts.clear();
        Deque<Long> q = starts.computeIfAbsent(ip == null || ip.isBlank() ? "?" : ip, k -> new ArrayDeque<>());
        synchronized (q) {
            while (!q.isEmpty() && now - q.peekFirst() > 600_000L) q.pollFirst();
            if (q.size() >= 12) throw new TooManyRequestsException("Too many payment attempts. Please wait a few minutes and try again.");
            q.addLast(now);
        }
    }

    private static String inactiveMessage(String status) {
        switch (status) {
            case "PAID": return "This payment link has already been paid.";
            case "EXPIRED": return "This payment link has expired.";
            case "CLOSED": return "This payment link is closed.";
            default: return "This payment link is not accepting payments.";
        }
    }

    private static String ownerState(String status) {
        switch (status) {
            case "COMPLETED": return "received";
            case "PAID_IN":
            case "PAYING_OUT": return "sending";
            case "PAYOUT_FAILED": return "delayed";
            case "REFUND_PENDING":
            case "REFUNDED":
            case "NEEDS_REVIEW": return "refunded";
            case "AWAITING_PAYMENT": return "waiting";
            default: return "failed";
        }
    }

    private static String clean(String v, int max) {
        if (v == null) return "";
        String c = v.replaceAll("[\\p{Cntrl}]", " ").trim().replaceAll("\\s+", " ");
        return c.length() > max ? c.substring(0, max).trim() : c;
    }

    /** The link owner's daily KYC limit for the kind of account the link pays into. */
    private long ownerDailyLimit(UUID ownerId, boolean bank) {
        com.glr.deenwallet.kyc.KycLimitService.Snapshot s = kyc.snapshot(ownerId);
        return bank ? s.bank().dailyLimitMinor() : s.mobileMoney().dailyLimitMinor();
    }

    private static String money(long minor) {
        return BigDecimal.valueOf(minor).movePointLeft(2).toPlainString();
    }

    private static String maskPhone(String phone) {
        if (phone == null || phone.length() < 7) return phone;
        return phone.substring(0, 4) + " ••• ••" + phone.substring(phone.length() - 3);
    }

    private static String maskAccount(String acct) {
        if (acct == null || acct.length() < 5) return acct;
        return "•••• " + acct.substring(acct.length() - 4);
    }


    public static class CreateRequest {
        private String title;
        private String note;
        private BigDecimal amount;
        private Boolean reusable;
        private Integer expiresInDays;
        private String destType;
        private String providerId;
        private String phone;
        private String bankProviderId;
        private String accountNumber;
        private String verificationToken;

        public String getTitle() { return title; }
        public void setTitle(String v) { this.title = v; }
        public String getNote() { return note; }
        public void setNote(String v) { this.note = v; }
        public BigDecimal getAmount() { return amount; }
        public void setAmount(BigDecimal v) { this.amount = v; }
        public Boolean getReusable() { return reusable; }
        public void setReusable(Boolean v) { this.reusable = v; }
        public Integer getExpiresInDays() { return expiresInDays; }
        public void setExpiresInDays(Integer v) { this.expiresInDays = v; }
        public String getDestType() { return destType; }
        public void setDestType(String v) { this.destType = v; }
        public String getProviderId() { return providerId; }
        public void setProviderId(String v) { this.providerId = v; }
        public String getPhone() { return phone; }
        public void setPhone(String v) { this.phone = v; }
        public String getBankProviderId() { return bankProviderId; }
        public void setBankProviderId(String v) { this.bankProviderId = v; }
        public String getAccountNumber() { return accountNumber; }
        public void setAccountNumber(String v) { this.accountNumber = v; }
        public String getVerificationToken() { return verificationToken; }
        public void setVerificationToken(String v) { this.verificationToken = v; }
    }

    public static class StartRequest {
        private String providerId;
        private String deviceKey;
        private BigDecimal amount;
        private String payerName;

        public String getProviderId() { return providerId; }
        public void setProviderId(String v) { this.providerId = v; }
        public String getDeviceKey() { return deviceKey; }
        public void setDeviceKey(String v) {
            String c = v == null ? "" : v.replaceAll("[^A-Za-z0-9_-]", "");
            this.deviceKey = c.length() > 40 ? c.substring(0, 40) : c;
        }
        public BigDecimal getAmount() { return amount; }
        public void setAmount(BigDecimal v) { this.amount = v; }
        private String account;
        public String getAccount() { return account; }
        public void setAccount(String v) {
            String c = v == null ? "" : v.replaceAll("[^0-9+]", "");
            this.account = c.length() > 16 ? c.substring(0, 16) : c;
        }
        public String getPayerName() { return payerName; }
        public void setPayerName(String v) { this.payerName = v; }
    }
}
