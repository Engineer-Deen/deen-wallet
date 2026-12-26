package com.glr.deenwallet.userwallet;

import com.glr.deenwallet.email.EmailService;
import com.glr.deenwallet.kyc.KycLimitService;
import com.glr.deenwallet.monime.CheckoutSessionResult;
import com.glr.deenwallet.monime.CreateCheckoutSessionRequest;
import com.glr.deenwallet.monime.CreatePaymentCodeRequest;
import com.glr.deenwallet.monime.Money;
import com.glr.deenwallet.monime.MonimeClient;
import com.glr.deenwallet.monime.MonimeProperties;
import com.glr.deenwallet.monime.PaymentCodeResult;
import com.glr.deenwallet.notification.NotificationService;
import com.glr.deenwallet.notification.PushNotificationService;
import com.glr.deenwallet.safety.MoneySafetyService;
import com.glr.deenwallet.transaction.ConversionFee;
import com.glr.deenwallet.transaction.TooManyRequestsException;
import com.glr.deenwallet.user.User;
import com.glr.deenwallet.user.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * The customer's DeenWallet balance. Money is added by card or bank on the provider's hosted checkout page, or by mobile money
 * with a USSD code the customer dials (a payment code), and is
 * collected into a separate provider account (MONIME_WALLET_FINANCIAL_ACCOUNT_ID), so it never mixes with the other accounts.
 * The balance is credited exactly once per top-up, and only after the provider itself confirms the payment.
 * On by default; WALLET_TOPUP_ENABLED=false in the env file would switch it off.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class UserWalletService {

    public static final String TOPUP = "TOPUP";
    public static final String SPEND = "SPEND";
    public static final String REFUND = "REFUND";
    public static final String RECEIVE = "RECEIVE";
    /** Free transfer between two DeenWallet balances: TRANSFER_OUT is the sender's row, TRANSFER_IN the receiver's. */
    public static final String TRANSFER_OUT = "TRANSFER_OUT";
    public static final String TRANSFER_IN = "TRANSFER_IN";
    public static final String PENDING = "PENDING";
    public static final String COMPLETED = "COMPLETED";
    public static final String FAILED = "FAILED";

    private final UserWalletRepository wallets;
    private final WalletEntryRepository entries;
    private final MonimeClient monime;
    private final MonimeProperties props;
    private final UserRepository users;
    private final KycLimitService kyc;
    private final MoneySafetyService safety;
    private final NotificationService notifications;
    private final PushNotificationService push;
    private final TransactionTemplate tx;
    private final EmailService email;

    @Value("${WALLET_TOPUP_ENABLED:true}")
    private boolean topupEnabled;

    /** Smallest and largest single top-up, in whole SLE. */
    @Value("${WALLET_TOPUP_MIN_SLE:1}")
    private long minSle;

    public record EntryView(UUID id, String kind, String status, String method, long amountMinor, long feeMinor,
                            String reference, Instant createdAt, Instant completedAt, String note, String txId) { }

    public record Summary(boolean enabled, long balanceMinor, boolean firstTopupDone, long minTopupMinor, long maxTopupMinor,
                          java.math.BigDecimal topupFeePercent, boolean kycVerified, List<EntryView> entries, boolean canSpend,
                          long maxBalanceMinor) { }

    /** redirectUrl is the hosted page (card, bank); ussdCode is the code to dial (mobile money). Only one of them is set. */
    public record Started(EntryView entry, String redirectUrl, String ussdCode) { }

    public record History(List<EntryView> entries, boolean hasMore) { }

    private static final int HISTORY_PAGE = 30;

    /** The whole wallet history, newest first, one page at a time. */
    public History history(UUID userId, int page) {
        int p = Math.max(0, Math.min(page, 500));
        List<EntryView> rows = entries.findByUserIdOrderByCreatedAtDesc(userId, PageRequest.of(p, HISTORY_PAGE)).stream()
                .map(UserWalletService::view).toList();
        return new History(rows, rows.size() == HISTORY_PAGE);
    }

    /**
     * Opens a payment that is still waiting again (the customer closed the screen before paying). The payment is checked first: if it was
     * already paid or has ended, the answer says so and there is no page to open. Only the customer's own add-money entry can be opened.
     */
    public Started resumeTopup(UUID userId, UUID entryId) {
        WalletEntry e = entries.findById(entryId)
                .filter(x -> userId.equals(x.getUserId()) && TOPUP.equals(x.getKind()))
                .orElseThrow(() -> new IllegalArgumentException("That payment was not found."));
        if (!PENDING.equals(e.getStatus())) return new Started(view(e), null, null);
        final boolean momo = "MOMO".equals(e.getMethod());
        String sid = providerRef(e);
        if (sid == null || sid.isBlank()) throw new IllegalStateException("This payment is not ready yet. Please try again in a moment.");
        try {
            settle(e, false);   // credits it if it was paid, closes it if it expired
        } catch (RuntimeException ex) {
            log.warn("Wallet top-up {} could not be checked: {}", e.getReference(), ex.toString());
        }
        WalletEntry fresh = entries.findById(entryId).orElse(e);
        if (!PENDING.equals(fresh.getStatus())) return new Started(view(fresh), null, null);
        if (momo) return new Started(view(fresh), null, fresh.getUssdCode());
        CheckoutSessionResult s;
        try {
            s = monime.getCheckoutSession(sid);
        } catch (RuntimeException ex) {
            throw new IllegalStateException("Could not open the payment page right now. Please try again.");
        }
        if (s == null || s.redirectUrl() == null || s.redirectUrl().isBlank()) {
            throw new IllegalStateException("Could not open the payment page right now. Please try again.");
        }
        return new Started(view(fresh), s.redirectUrl(), null);
    }

    private static EntryView view(WalletEntry e) {
        return new EntryView(e.getId(), e.getKind(), e.getStatus(), e.getMethod(), e.getAmountMinor(), e.getFeeMinor(),
                e.getReference(), e.getCreatedAt(), e.getCompletedAt(), e.getNote(), cleanId(e));
    }

    private static final java.util.regex.Pattern ID_TAIL = java.util.regex.Pattern.compile("([0-9a-fA-F]{8})-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");
    private static final java.time.format.DateTimeFormatter ID_DAY = java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd").withZone(java.time.ZoneOffset.UTC);

    /**
     * The clean transaction ID a customer sees for a wallet movement: WL-20261214-1A2B3C4D. The code part comes from the id inside the
     * reference (so the sender and the receiver of one DeenWallet transfer see the same ID); the long random reference is never shown.
     */
    public static String cleanId(WalletEntry e) {
        return cleanId(e.getReference(), e.getId(), e.getCreatedAt());
    }

    public static String cleanId(String reference, UUID id, Instant createdAt) {
        String hex = null;
        if (reference != null) {
            java.util.regex.Matcher m = ID_TAIL.matcher(reference);
            if (m.find()) hex = m.group(1);
        }
        if (hex == null) hex = id.toString().substring(0, 8);
        return "WL-" + ID_DAY.format(createdAt == null ? Instant.now() : createdAt) + "-" + hex.toUpperCase(Locale.ROOT);
    }

    /** The provider's id for this top-up: the payment code for mobile money, the checkout page for card and bank. */
    private static String providerRef(WalletEntry e) {
        return "MOMO".equals(e.getMethod()) ? e.getPaymentCodeId() : e.getCheckoutSessionId();
    }

    private String walletAccount() {
        String id = props.walletFinancialAccountId();
        return id == null ? "" : id.trim();
    }

    /** Adding money is on only when it is switched on AND the separate provider account is set. */
    public boolean enabled() {
        return topupEnabled && !walletAccount().isEmpty();
    }

    /** The provider account the wallet money sits in (blank when not set). */
    public String walletAccountId() {
        return walletAccount();
    }

    /** Paying for services from the balance only needs the wallet account to be set, so a balance is never stranded if adding money is switched off. */
    /** Adds the leones of a crypto cash out to the customer's balance, once (the reference is the cash out id). Run inside the caller's transaction. */
    public boolean creditFromCrypto(UUID userId, UUID cashoutId, long amountMinor, String note) {
        if (amountMinor <= 0) throw new IllegalArgumentException("Nothing to add.");
        final String ref = "cc-" + cashoutId;
        if (entries.findByReference(ref).isPresent()) return false;
        wallets.ensure(userId);
        wallets.credit(userId, amountMinor);
        entries.save(WalletEntry.builder().id(UUID.randomUUID()).userId(userId).kind(RECEIVE).status(COMPLETED).method("CRYPTO")
                .amountMinor(amountMinor).feeMinor(0L).reference(ref).note(note).completedAt(java.time.Instant.now()).build());
        return true;
    }

    /** For an agent or admin paying money into a customer's balance: refuses when it would take the balance above its maximum. */
    public void requireRoomToReceive(UUID userId, long addMinor) {
        long balance = wallets.findById(userId).map(UserWallet::getBalanceMinor).orElse(0L);
        if (!kyc.hasRoom(userId, balance, addMinor)) {
            throw new IllegalArgumentException("This customer's DeenWallet cannot hold that much. It would go above the most the account can hold (SLE "
                    + BigDecimal.valueOf(kyc.maxBalanceMinor(userId), 2).toPlainString() + ").");
        }
    }

    public boolean canSpend() {
        return !walletAccount().isEmpty();
    }

    /** What the customer pays on top of the amount: the provider's collection fee (the 1% deposit part of the standard fee). */
    static long topupFee(long amountMinor) {
        return ConversionFee.calculate(amountMinor).monimeDepositFeeValue();
    }

    // Read
    public Summary summary(UUID userId) {
        try {
            refreshPending(userId);
        } catch (RuntimeException e) {
            log.warn("Wallet refresh failed for {}: {}", userId, e.toString());
        }
        UserWallet w = wallets.findById(userId).orElse(null);
        List<EntryView> recent = entries.findByUserIdOrderByCreatedAtDesc(userId, PageRequest.of(0, 30)).stream()
                .map(UserWalletService::view).toList();
        return new Summary(enabled(), w == null ? 0L : w.getBalanceMinor(), w != null && w.getFirstTopupAt() != null,
                minSle * 100L, 0L, com.glr.deenwallet.settings.PlatformSettings.get(com.glr.deenwallet.settings.PlatformSettings.TRANSFER_COLLECT), kyc.isVerified(userId), recent,
                w != null && w.getFirstTopupAt() != null && canSpend(), kyc.maxBalanceMinor(userId));
    }

    // Add money
    /**
     * Starts a top-up: saves a PENDING row, then creates either the provider's hosted checkout page (card or bank) or, for mobile money,
     * a payment code whose USSD code the customer dials. Both settle into the wallet account. Nothing is credited here.
     * Not @Transactional on purpose: the provider call is slow I/O.
     */
    public Started startTopup(UUID userId, String method, BigDecimal amount, String returnBase) {
        safety.requireOpenForCustomers();
        User u = users.findById(userId).orElseThrow(() -> new IllegalArgumentException("User not found"));
        if (!u.isActive()) throw new IllegalStateException("Account is inactive. Please contact support.");
        if (u.isLocked()) throw new IllegalStateException("Account is locked. Please contact support.");
        if (!u.isEmailVerified()) throw new IllegalStateException("Please verify your email first.");
        if (!enabled()) throw new IllegalStateException("Adding money is not available right now. Please try again later.");

        String m = method == null ? "" : method.trim().toUpperCase(Locale.ROOT);
        if (!m.equals("CARD") && !m.equals("BANK") && !m.equals("MOMO")) throw new IllegalArgumentException("Choose card, bank or mobile money.");

        long minor = toMinor(amount);
        if (minor < minSle * 100L) throw new IllegalArgumentException("The smallest amount you can add is SLE " + minSle + ".");
        kyc.enforceGeneral(userId, minor);   // the daily limit for this customer (not verified or verified)
        long held = wallets.findById(userId).map(UserWallet::getBalanceMinor).orElse(0L)
                + entries.sumByUserIdAndKindAndStatusAndCreatedAtAfter(userId, TOPUP, PENDING, Instant.now().minus(30, ChronoUnit.MINUTES));
        kyc.enforceBalance(userId, held, minor);   // and the most the balance may hold
        long fee = topupFee(minor);

        long open = entries.countByUserIdAndKindAndStatusAndCreatedAtAfter(userId, TOPUP, PENDING, Instant.now().minus(30, ChronoUnit.MINUTES));
        if (open >= 3) throw new TooManyRequestsException("You have several payments waiting. Please finish or wait a few minutes before adding more.");

        final UUID id = UUID.randomUUID();
        final String reference = "wt-" + id;
        tx.executeWithoutResult(s -> entries.save(WalletEntry.builder()
                .id(id).userId(userId).kind(TOPUP).status(PENDING).method(m)
                .amountMinor(minor).feeMinor(fee).reference(reference).build()));

        if ("MOMO".equals(m)) return startMomo(id, reference, minor, fee);

        final CheckoutSessionResult session;
        try {
            session = monime.createCheckoutSession(CreateCheckoutSessionRequest.walletTopup(
                    "CARD".equals(m), "DeenWallet Transfer - Add money", returnBase + "?topup=1", returnBase + "?cancel=1",
                    reference, minor, fee, walletAccount()), "wtopup-" + id);
        } catch (org.springframework.web.client.RestClientResponseException | org.springframework.web.client.ResourceAccessException e) {
            throw providerError(e, id, reference);
        }
        if (session == null || session.id() == null || session.id().isBlank()
                || session.redirectUrl() == null || session.redirectUrl().isBlank()) {
            tx.executeWithoutResult(s -> entries.markFailed(id, "No checkout page returned"));
            throw new IllegalStateException("Adding money is not available right now. Please try again later.");
        }
        tx.executeWithoutResult(s -> entries.attachSession(id, session.id()));
        WalletEntry saved = entries.findById(id).orElseThrow(() -> new IllegalStateException("Top-up disappeared"));
        return new Started(view(saved), session.redirectUrl(), null);
    }

    /**
     * Mobile money: creates a payment code in the wallet account and gives the customer its USSD code to dial. No paying number is
     * set, so the code can be dialled from any Orange Money or Africell Money number and the provider asks for the number itself.
     */
    private Started startMomo(UUID id, String reference, long minor, long fee) {
        final PaymentCodeResult code;
        try {
            code = monime.createPaymentCode(CreatePaymentCodeRequest.oneTime(
                    "DeenWallet Transfer - Add money", new Money("SLE", minor + fee), null, reference)
                    .withFinancialAccount(walletAccount()), "wtopup-" + id);
        } catch (org.springframework.web.client.RestClientResponseException | org.springframework.web.client.ResourceAccessException e) {
            throw providerError(e, id, reference);
        }
        if (code == null || code.id() == null || code.id().isBlank() || code.ussdCode() == null || code.ussdCode().isBlank()) {
            tx.executeWithoutResult(s -> entries.markFailed(id, "No payment code returned"));
            throw new IllegalStateException("Adding money is not available right now. Please try again later.");
        }
        tx.executeWithoutResult(s -> entries.attachPaymentCode(id, code.id(), code.ussdCode()));
        WalletEntry saved = entries.findById(id).orElseThrow(() -> new IllegalStateException("Top-up disappeared"));
        return new Started(view(saved), null, saved.getUssdCode());
    }

    /**
     * What to tell the customer when the provider call failed. A clear refusal closes the entry. An unclear answer leaves it PENDING,
     * because the provider may have created the payment: a payment made on it is still found by its reference.
     */
    private IllegalStateException providerError(RuntimeException e, UUID id, String reference) {
        if (e instanceof org.springframework.web.client.RestClientResponseException r) {
            int st = r.getStatusCode().value();
            if (st == 429 || st == 408 || st == 409 || st >= 500) {
                log.warn("Wallet top-up unclear for {}: status {}", reference, st);
                return new IllegalStateException("Adding money is not available right now. Please try again in a moment.");
            }
            log.warn("Wallet top-up rejected for {}: status {} body {}", reference, st, r.getResponseBodyAsString());
            tx.executeWithoutResult(s -> entries.markFailed(id, "Rejected by the payment provider"));
            return new IllegalStateException("Adding money is not available right now. Please try again later.");
        }
        log.warn("Wallet top-up timed out for {}: {}", reference, e.getMessage());
        return new IllegalStateException("Adding money is not available right now. Please try again in a moment.");
    }

    private static long toMinor(BigDecimal amount) {
        if (amount == null) throw new IllegalArgumentException("Enter an amount.");
        try {
            return amount.setScale(2, java.math.RoundingMode.UNNECESSARY).movePointRight(2).longValueExact();
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException("Enter an amount with at most 2 decimals.");
        }
    }

    // Confirming a payment
    /**
     * The provider says a hosted checkout page was paid. Returns true when that page belongs to a wallet top-up (so the caller must not
     * treat it as a transfer), false when it is something else. Throws while the provider cannot yet confirm, so the webhook is retried.
     */
    public boolean onCheckoutCompleted(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return false;
        Optional<WalletEntry> found = entries.findByCheckoutSessionId(sessionId);
        if (found.isEmpty()) {
            // A top-up whose page was created but whose answer never reached us has no session id yet, so it is matched by its reference.
            if (entries.countByKindAndStatusAndMethodNotAndCheckoutSessionIdIsNull(TOPUP, PENDING, "MOMO") == 0) return false;
            try {
                CheckoutSessionResult s = monime.getCheckoutSession(sessionId);
                if (s == null || s.reference() == null || !s.reference().startsWith("wt-")) return false;
                found = entries.findByReference(s.reference());
                if (found.isEmpty()) return false;
                final UUID id = found.get().getId();
                tx.executeWithoutResult(st -> entries.attachSession(id, sessionId));
                found = entries.findById(id);
            } catch (RuntimeException e) {
                log.warn("Could not look up checkout session {}: {}", sessionId, e.toString());
                return false;
            }
        }
        settle(found.get(), true);
        return true;
    }

    /**
     * The provider says a mobile money payment code was paid. Returns true when the code belongs to a wallet top-up (so the caller must
     * not treat it as a transfer), false when it is something else. Throws while the provider cannot yet confirm, so the webhook is retried.
     */
    public boolean onPaymentCodeProcessed(String codeId) {
        Optional<WalletEntry> found = findByPaymentCode(codeId);
        if (found.isEmpty()) return false;
        settle(found.get(), true);
        return true;
    }

    /** The provider says a mobile money payment code failed, expired or was cancelled. Returns true when it belongs to a wallet top-up. */
    public boolean onPaymentCodeEnded(String codeId) {
        Optional<WalletEntry> found = findByPaymentCode(codeId);
        if (found.isEmpty()) return false;
        final UUID id = found.get().getId();
        tx.executeWithoutResult(st -> entries.markFailed(id, "Payment was not completed"));
        return true;
    }

    private Optional<WalletEntry> findByPaymentCode(String codeId) {
        if (codeId == null || codeId.isBlank()) return Optional.empty();
        Optional<WalletEntry> found = entries.findByPaymentCodeId(codeId);
        if (found.isPresent()) return found;
        // A top-up whose code was created but whose answer never reached us has no code id yet, so it is matched by its reference.
        if (entries.countByKindAndStatusAndMethodAndPaymentCodeIdIsNull(TOPUP, PENDING, "MOMO") == 0) return Optional.empty();
        try {
            PaymentCodeResult c = monime.getPaymentCode(codeId);
            if (c == null || c.reference() == null || !c.reference().startsWith("wt-")) return Optional.empty();
            Optional<WalletEntry> byRef = entries.findByReference(c.reference());
            if (byRef.isEmpty() || !"MOMO".equals(byRef.get().getMethod())) return Optional.empty();
            final UUID id = byRef.get().getId();
            tx.executeWithoutResult(st -> entries.attachPaymentCode(id, codeId, c.ussdCode()));
            return entries.findById(id);
        } catch (RuntimeException ex) {
            log.warn("Could not look up payment code {}: {}", codeId, ex.toString());
            return Optional.empty();
        }
    }

    /**
     * Reads the page back from the provider and credits the balance only when the provider itself says it was paid, for exactly
     * the amount that was requested. strict = the webhook path: an unconfirmed page throws so the webhook is retried.
     */
    private void settle(WalletEntry e, boolean strict) {
        if (COMPLETED.equals(e.getStatus())) return;
        if ("MOMO".equals(e.getMethod())) { settleCode(e, strict); return; }
        String sid = e.getCheckoutSessionId();
        if (sid == null || sid.isBlank()) return;
        CheckoutSessionResult s = monime.getCheckoutSession(sid);
        if (s == null) {
            if (strict) throw new IllegalStateException("The payment provider did not answer for wallet top-up " + e.getReference() + "; will retry.");
            return;
        }
        String st = s.status() == null ? "" : s.status().toLowerCase(Locale.ROOT);
        if (st.equals("completed")) {
            if (amountMatches(e, s.total())) credit(e);
        } else if (st.equals("cancelled") || st.equals("canceled") || st.equals("expired")) {
            tx.executeWithoutResult(x -> entries.markFailed(e.getId(), "Payment " + st));
        } else if (strict) {
            throw new IllegalStateException("The payment provider does not yet confirm wallet top-up " + e.getReference()
                    + " (status: " + (st.isEmpty() ? "unknown" : st) + "); will retry.");
        }
    }

    /**
     * Mobile money: reads the payment code back from the provider and credits the balance only when it says "processed", for exactly
     * the amount that was requested. strict = the webhook path: an unconfirmed code throws so the webhook is retried.
     */
    private void settleCode(WalletEntry e, boolean strict) {
        String pid = e.getPaymentCodeId();
        if (pid == null || pid.isBlank()) return;
        PaymentCodeResult c = monime.getPaymentCode(pid);
        if (c == null) {
            if (strict) throw new IllegalStateException("The payment provider did not answer for wallet top-up " + e.getReference() + "; will retry.");
            return;
        }
        String st = c.status() == null ? "" : c.status().toLowerCase(Locale.ROOT);
        if (st.equals("processed") || st.equals("completed")) {
            if (amountMatches(e, c.amount())) credit(e);
        } else if (st.equals("failed") || st.equals("expired") || st.equals("cancelled") || st.equals("canceled")) {
            tx.executeWithoutResult(x -> entries.markFailed(e.getId(), "Payment " + st));
        } else if (strict) {
            throw new IllegalStateException("The payment provider does not yet confirm wallet top-up " + e.getReference()
                    + " (status: " + (st.isEmpty() ? "unknown" : st) + "); will retry.");
        } else if (e.getCreatedAt().isBefore(Instant.now().minus(60, ChronoUnit.MINUTES))) {
            tx.executeWithoutResult(x -> entries.markFailed(e.getId(), "Payment was not received in time"));   // a code only lasts 10 minutes
        }
    }

    /**
     * True when the provider's total is exactly what was asked (amount plus fee, in SLE). A missing total passes: the provider only
     * reports the amount of something it says was paid. Otherwise an alert is raised, nothing is credited and false is returned.
     */
    private boolean amountMatches(WalletEntry e, Money total) {
        long expected = e.getAmountMinor() + e.getFeeMinor();
        if (total != null && (total.value() != expected
                || (total.currency() != null && !total.currency().equalsIgnoreCase("SLE")))) {
            safety.alertOnce("wallet-amount:" + e.getId(), "WALLET_TOPUP_AMOUNT", "Wallet top-up amount does not match",
                    "Wallet top-up " + e.getReference() + ": the payment provider shows " + total.value() + " " + total.currency()
                            + " but we asked for " + expected + ". The balance was NOT credited. Check the Monime dashboard.");
            return false;
        }
        return true;
    }

    /** Flips the row to COMPLETED and adds the money in ONE transaction; only the caller that flipped it credits. */
    private void credit(WalletEntry e) {
        final Instant now = Instant.now();
        Boolean credited = tx.execute(s -> {
            if (entries.markCompleted(e.getId(), now) != 1) return false;
            wallets.ensure(e.getUserId());
            wallets.credit(e.getUserId(), e.getAmountMinor());
            // The fee the customer pays on top is Monime's own collection fee (Monime keeps it), so there is nothing of ours to move.
            return true;
        });
        if (!Boolean.TRUE.equals(credited)) return;
        log.info("Wallet top-up {} credited: {} minor units to user {}", e.getReference(), e.getAmountMinor(), e.getUserId());
        try {
            String msg = "SLE " + BigDecimal.valueOf(e.getAmountMinor(), 2).toPlainString() + " was added to your DeenWallet balance.";
            notifications.create(e.getUserId(), "WALLET_TOPUP", "CREDIT - Money added", msg, null, null);
            push.sendToUser(e.getUserId(), "CREDIT - Money added", msg, Map.of("type", "WALLET_TOPUP"));
        } catch (RuntimeException ex) {
            log.warn("Could not notify user {} about wallet top-up: {}", e.getUserId(), ex.toString());
        }
        String how = "BANK".equals(e.getMethod()) ? "bank" : "MOMO".equals(e.getMethod()) ? "mobile money" : "card";
        emailActivity(e.getUserId(), "CREDIT: Money added to your DeenWallet balance", "CREDIT - Money added",
                "Your DeenWallet balance was topped up successfully.", e.getAmountMinor(), "Added by " + how);
    }

    /** Emails the customer about a movement on the balance. Never throws: a mail problem must not touch the money. */
    private void emailActivity(UUID userId, String subject, String headline, String lead, long amountMinor, String detail) {
        try {
            users.findById(userId).ifPresent(u -> email.sendWalletActivityEmail(u.getEmail(), subject, headline, lead,
                    BigDecimal.valueOf(amountMinor, 2).toPlainString(), detail,
                    wallets.findById(userId).map(w -> BigDecimal.valueOf(w.getBalanceMinor(), 2).toPlainString()).orElse(null)));
        } catch (RuntimeException ex) {
            log.warn("Could not queue the wallet email for user {}: {}", userId, ex.toString());
        }
    }

    /**
     * Tells the customer (in-app notification, push pop-up and email) that money was taken from the balance. Call it AFTER the
     * database transaction that took the money has committed. Never throws.
     */
    public void notifySpend(UUID userId, long totalMinor, String note) {
        String what = note == null || note.isBlank() ? "" : " " + clip(note) + ".";
        String msg = "SLE " + BigDecimal.valueOf(totalMinor, 2).toPlainString() + " was taken from your DeenWallet balance." + what;
        try {
            notifications.create(userId, "WALLET_SPEND", "DEBIT - Paid from your balance", msg, null, null);
            push.sendToUser(userId, "DEBIT - Paid from your balance", msg, Map.of("type", "WALLET_SPEND"));
        } catch (RuntimeException ex) {
            log.warn("Could not notify user {} about a wallet payment: {}", userId, ex.toString());
        }
        emailActivity(userId, "DEBIT: Paid from your DeenWallet balance", "DEBIT - Paid from your balance",
                "Money was taken from your DeenWallet balance for a payment you made.", totalMinor, note);
    }

    /** Emails the customer that a refund went back to the balance (the in-app notice and push are sent by the caller). Never throws. */
    public void emailRefund(UUID userId, long totalMinor, String note) {
        emailActivity(userId, "CREDIT: Refund added to your DeenWallet balance", "CREDIT - Refund received",
                "A payment was returned to your DeenWallet balance.", totalMinor, note);
    }

    // Paying for services
    private static String clip(String s) {
        if (s == null) return null;
        String c = s.trim();
        return c.length() > 200 ? c.substring(0, 200) : c;
    }

    /**
     * Takes the money for a transfer out of the balance. MUST run inside the caller's transaction, so the debit and the transfer's
     * "paid" mark commit together. Returns false when the balance is too low (nothing is changed). Safe to repeat for the same transfer.
     */
    public boolean debitForTransaction(UUID userId, UUID transactionId, long totalMinor, long feeMinor, String note) {
        if (totalMinor <= 0) throw new IllegalArgumentException("Nothing to pay.");
        final String ref = "ws-" + transactionId;
        if (entries.findByReference(ref).isPresent()) return true;
        wallets.ensure(userId);
        if (wallets.debit(userId, totalMinor) != 1) return false;
        entries.save(WalletEntry.builder().id(UUID.randomUUID()).userId(userId).kind(SPEND).status(COMPLETED).method("WALLET")
                .amountMinor(totalMinor).feeMinor(Math.max(0L, feeMinor)).reference(ref).note(clip(note)).completedAt(Instant.now()).build());
        return true;
    }

    /** True when the money for this transfer was taken from a balance. */
    public boolean spendExists(UUID transactionId) {
        return entries.findByReference("ws-" + transactionId).isPresent();
    }

    /** True when the ledger shows exactly this amount was taken for this transfer (the proof of payment for a wallet-funded transfer). */
    public boolean spendMatches(UUID transactionId, long totalMinor) {
        return entries.findByReference("ws-" + transactionId)
                .filter(e -> SPEND.equals(e.getKind()) && COMPLETED.equals(e.getStatus()) && e.getAmountMinor() == totalMinor)
                .isPresent();
    }

    /** Puts a transfer's money back into the balance, once. MUST run inside the caller's transaction. Returns false when it was already refunded. */
    public boolean refundForTransaction(UUID userId, UUID transactionId, long totalMinor, String note) {
        if (totalMinor <= 0) throw new IllegalArgumentException("Nothing to refund.");
        final String ref = "wr-" + transactionId;
        if (entries.findByReference(ref).isPresent()) return false;
        wallets.ensure(userId);
        wallets.credit(userId, totalMinor);
        entries.save(WalletEntry.builder().id(UUID.randomUUID()).userId(userId).kind(REFUND).status(COMPLETED).method("WALLET")
                .amountMinor(totalMinor).feeMinor(0L).reference(ref).note(clip(note)).completedAt(Instant.now()).build());
        return true;
    }

    /**
     * Adds the money of a payment link that pays into this balance, once per payment. MUST run inside the caller's transaction, so the
     * credit and the payment's "completed" mark commit together. Returns false when it was already credited.
     */
    public boolean creditFromLink(UUID userId, UUID transactionId, long amountMinor, String note) {
        if (amountMinor <= 0) throw new IllegalArgumentException("Nothing to add.");
        final String ref = "wl-" + transactionId;
        if (entries.findByReference(ref).isPresent()) return false;
        wallets.ensure(userId);
        wallets.credit(userId, amountMinor);
        entries.save(WalletEntry.builder().id(UUID.randomUUID()).userId(userId).kind(RECEIVE).status(COMPLETED).method("LINK")
                .amountMinor(amountMinor).feeMinor(0L).reference(ref).note(clip(note)).completedAt(Instant.now()).build());
        return true;
    }

    /** Refuses a card payment that would go over the customer's daily limit or the most the balance may hold. */
    public void requireRoomForCard(UUID userId, long minor) {
        kyc.enforceGeneral(userId, minor);
        long balance = wallets.findById(userId).map(UserWallet::getBalanceMinor).orElse(0L);
        kyc.enforceBalance(userId, balance, minor);
    }

    /** Same as above for a payment made from the card: only the daily limit counts, because the leones are used at once and the balance does not grow. */
    public void requireRoomForCardPay(UUID userId, long minor) {
        kyc.enforceGeneral(userId, minor);
    }

    /** Adds the leones of a settled card payment, once per payment. MUST run inside the caller's transaction. Returns false when it was already credited. */
    public boolean creditFromCard(UUID userId, UUID chargeId, long amountMinor, String note) {
        if (amountMinor <= 0) throw new IllegalArgumentException("Nothing to add.");
        final String ref = "cd-" + chargeId;
        if (entries.findByReference(ref).isPresent()) return false;
        wallets.ensure(userId);
        wallets.credit(userId, amountMinor);
        entries.save(WalletEntry.builder().id(UUID.randomUUID()).userId(userId).kind(TOPUP).status(COMPLETED).method("CARD")
                .amountMinor(amountMinor).feeMinor(0L).reference(ref).note(clip(note)).completedAt(Instant.now()).build());
        return true;
    }

    /** Tells the customer (in-app, push and email) that a card payment reached the balance. Call it AFTER the credit has committed. Never throws. */
    public void notifyCardCredit(UUID userId, long amountMinor) {
        String msg = "SLE " + BigDecimal.valueOf(amountMinor, 2).toPlainString() + " was added to your DeenWallet balance from your card.";
        try {
            notifications.create(userId, "WALLET_TOPUP", "CREDIT - Money added", msg, null, null);
            push.sendToUser(userId, "CREDIT - Money added", msg, Map.of("type", "WALLET_TOPUP"));
        } catch (RuntimeException ex) {
            log.warn("Could not notify user {} about a card payment: {}", userId, ex.toString());
        }
        emailActivity(userId, "CREDIT: Money added to your DeenWallet balance", "CREDIT - Money added",
                "Your DeenWallet balance was topped up successfully.", amountMinor, "Added by card");
    }

    /**
     * Adds money sent from abroad (Receive from Abroad), once per payment. MUST run inside the caller's transaction, so the credit and the
     * payment's "completed" mark commit together. Returns false when it was already credited. The money itself reaches the wallet account in
     * the provider by a manual move that the admin tracks, so the balance is credited here the moment the payer's payment is confirmed.
     */
    public boolean creditFromAbroad(UUID userId, UUID paymentId, long amountMinor, String note) {
        if (amountMinor <= 0) throw new IllegalArgumentException("Nothing to add.");
        final String ref = "ab-" + paymentId;
        if (entries.findByReference(ref).isPresent()) return false;
        wallets.ensure(userId);
        wallets.credit(userId, amountMinor);
        entries.save(WalletEntry.builder().id(UUID.randomUUID()).userId(userId).kind(RECEIVE).status(COMPLETED).method("ABROAD")
                .amountMinor(amountMinor).feeMinor(0L).reference(ref).note(clip(note)).completedAt(Instant.now()).build());
        return true;
    }

    /** Tells the customer (in-app, push and email) about money received from abroad. Call it AFTER the credit has committed. Never throws. */
    public void notifyReceivedAbroad(UUID userId, long amountMinor, String fromName, String sentText, String reason, List<String[]> details) {
        String amt = BigDecimal.valueOf(amountMinor, 2).toPlainString();
        String msg = "SLE " + amt + " received from " + fromName + " abroad (" + sentText + ") on DeenWallet Transfer."
                + (reason == null || reason.isBlank() ? "" : " Reason: " + reason);
        try {
            notifications.create(userId, "WALLET_TOPUP", "CREDIT - Money received from abroad", msg, null, null);
            push.sendToUser(userId, "CREDIT - Money received from abroad", msg, Map.of("type", "WALLET_TOPUP"));
        } catch (RuntimeException ex) {
            log.warn("Could not notify user {} about money from abroad: {}", userId, ex.toString());
        }
        try {
            users.findById(userId).ifPresent(u -> {
                List<String[]> rows = new java.util.ArrayList<>();
                rows.add(new String[] {"Amount received", "SLE " + amt});
                if (details != null) rows.addAll(details);
                wallets.findById(userId).ifPresent(w -> rows.add(new String[] {"DeenWallet balance", "SLE " + BigDecimal.valueOf(w.getBalanceMinor(), 2).toPlainString()}));
                email.sendAbroadReceivedEmail(u.getEmail(), fromName + " sent you money from abroad.", rows);
            });
        } catch (RuntimeException ex) {
            log.warn("Could not queue the money-from-abroad email for user {}: {}", userId, ex.toString());
        }
    }

    // Free transfers between DeenWallet customers
    /** Who a transfer would go to: the name shown to the sender so a wrong number is caught before any money moves. */
    public record TransferTarget(String name) { }

    public record Transferred(long amountMinor, String toName, long balanceMinor) { }

    /** "Mohamed K." - used in what the RECEIVER sees about the sender, so the full name of a sender is not shown to a stranger. */
    private static String shortName(User u) {
        String full = u.getFullName() == null ? "" : u.getFullName().trim();
        if (full.isEmpty()) return "DeenWallet customer";
        String[] p = full.split("\\s+");
        return p.length == 1 ? p[0] : p[0] + " " + Character.toUpperCase(p[p.length - 1].charAt(0)) + ".";
    }

    /** The full name, shown to the person who is sending money so they know exactly who receives it. */
    private static String fullName(User u) {
        String full = u.getFullName() == null ? "" : u.getFullName().trim().replaceAll("\\s+", " ");
        return full.isEmpty() ? "DeenWallet customer" : full;
    }

    /** Finds the receiving customer by phone (+232, with or without the code) or by the 9-digit account number. */
    private User findTransferRecipient(UUID senderId, String to) {
        User u = findCustomerByNumber(to);
        if (u.getId().equals(senderId)) throw new IllegalArgumentException("You cannot send money to yourself.");
        return u;
    }

    /** The customer a phone number or 9-digit account number belongs to (active, unlocked, email verified); throws when there is none. */
    public User findCustomerByNumber(String to) {
        String q = to == null ? "" : to.replaceAll("[\\s-]", "");
        Optional<User> found;
        // Customers are used to writing their number with a leading 0 (076123456). Account numbers never start with 0,
        // so a 9-digit entry that starts with 0 is a phone number. +232, 232 and 0 or no 0 all reach the same account.
        if (q.matches("[1-9]\\d{8}")) {
            found = users.findByAccountNumber(q);
        } else {
            String digits = q.startsWith("+") ? q.substring(1) : q;
            if (digits.matches("0\\d{8}")) digits = digits.substring(1);
            else if (digits.matches("2320\\d{8}")) digits = "232" + digits.substring(4);
            String phone = digits.matches("\\d{8}") ? "+232" + digits : digits.matches("232\\d{8}") ? "+" + digits : null;
            if (phone == null) throw new IllegalArgumentException("Enter their DeenWallet phone number or 9-digit account number.");
            found = users.findByPhoneAndRole(phone, "USER");
        }
        User u = found.filter(x -> "USER".equals(x.getRole()) && x.isActive() && !x.isLocked() && x.isEmailVerified())
                .orElseThrow(() -> new IllegalArgumentException("We could not find a DeenWallet account with that number."));
        return u;
    }

    private void requireCanSend(UUID senderId) {
        safety.requireOpenForCustomers();
        if (!canSpend()) throw new IllegalStateException("Paying from your DeenWallet balance is not available right now.");
        User s = users.findById(senderId).orElseThrow(() -> new IllegalArgumentException("User not found"));
        if (!s.isActive()) throw new IllegalStateException("Account is inactive. Please contact support.");
        if (s.isLocked()) throw new IllegalStateException("Account is locked. Please contact support.");
        if (!s.isEmailVerified()) throw new IllegalStateException("Please verify your email first.");
    }

    /** Shows who the number belongs to (full name) before the customer sends. */
    public TransferTarget lookupTransferRecipient(UUID senderId, String to) {
        requireCanSend(senderId);
        return new TransferTarget(fullName(findTransferRecipient(senderId, to)));
    }

    /**
     * Moves money from one DeenWallet balance to another. It is free and instant, and no money leaves the wallet account: every balance
     * sits in the same provider account, so this is only a change of who owns what. The debit, the credit and both history rows commit
     * together or not at all. The balances are touched in a fixed order so two opposite transfers can never wait on each other.
     */
    public Transferred transfer(UUID senderId, String to, BigDecimal amount, String note) {
        requireCanSend(senderId);
        final long minor = toMinor(amount);
        if (minor < 100) throw new IllegalArgumentException("Amount must be at least 1.00");
        final User sender = users.findById(senderId).orElseThrow(() -> new IllegalArgumentException("User not found"));
        final User rcpt = findTransferRecipient(senderId, to);
        final UUID rid = rcpt.getId();
        final UUID transferId = UUID.randomUUID();
        final String cleanNote = note == null ? "" : note.replaceAll("[\\p{Cntrl}<>]", " ").trim();
        final String suffix = cleanNote.isEmpty() ? "" : " - " + cleanNote;
        final String low = "Your balance is too low for this.";
        final Instant now = Instant.now();

        Long balance = tx.execute(s -> {
            wallets.ensure(senderId);
            wallets.ensure(rid);
            if (!kyc.hasRoom(rid, wallets.findById(rid).map(UserWallet::getBalanceMinor).orElse(0L), minor)) {
                throw new IllegalArgumentException("This person's DeenWallet cannot receive that amount right now.");
            }
            if (senderId.compareTo(rid) < 0) {
                if (wallets.debit(senderId, minor) != 1) throw new IllegalArgumentException(low);
                wallets.credit(rid, minor);
            } else {
                wallets.credit(rid, minor);
                if (wallets.debit(senderId, minor) != 1) throw new IllegalArgumentException(low);   // rolls the credit back too
            }
            entries.save(WalletEntry.builder().id(UUID.randomUUID()).userId(senderId).kind(TRANSFER_OUT).status(COMPLETED).method("DEEN")
                    .amountMinor(minor).feeMinor(0L).reference("dt-out-" + transferId).note(clip("To " + fullName(rcpt) + suffix)).completedAt(now).build());
            entries.save(WalletEntry.builder().id(UUID.randomUUID()).userId(rid).kind(TRANSFER_IN).status(COMPLETED).method("DEEN")
                    .amountMinor(minor).feeMinor(0L).reference("dt-in-" + transferId).note(clip("From " + shortName(sender) + suffix)).completedAt(now).build());
            return wallets.findById(senderId).map(UserWallet::getBalanceMinor).orElse(0L);
        });
        log.info("DeenWallet transfer {}: {} minor units from user {} to user {}", transferId, minor, senderId, rid);

        String amt = BigDecimal.valueOf(minor, 2).toPlainString();
        try {
            String outMsg = "You sent SLE " + amt + " to " + fullName(rcpt) + " - no fee.";
            notifications.create(senderId, "WALLET_SPEND", "DEBIT - Sent to " + fullName(rcpt), outMsg, null, null);
            push.sendToUser(senderId, "DEBIT - Sent to " + fullName(rcpt), outMsg, Map.of("type", "WALLET_SPEND"));
            String inMsg = shortName(sender) + " sent you SLE " + amt + " on DeenWallet Transfer.";
            notifications.create(rid, "WALLET_TOPUP", "CREDIT - Money received", inMsg, null, null);
            push.sendToUser(rid, "CREDIT - Money received", inMsg, Map.of("type", "WALLET_TOPUP"));
        } catch (RuntimeException ex) {
            log.warn("Could not notify about DeenWallet transfer {}: {}", transferId, ex.toString());
        }
        emailActivity(senderId, "DEBIT: Money sent to " + fullName(rcpt), "DEBIT - Money sent",
                "You sent money to another DeenWallet customer. There was no fee.", minor, "To " + fullName(rcpt) + suffix);
        emailActivity(rid, "CREDIT: Money received on DeenWallet", "CREDIT - Money received",
                shortName(sender) + " sent you money.", minor, "From " + shortName(sender) + suffix);
        return new Transferred(minor, fullName(rcpt), balance == null ? 0L : balance);
    }

    /**
     * Adds money an admin sent (Wallet screen, Send to customer), once per transfer. MUST run inside the caller's transaction, so the credit
     * and the transfer's COMPLETED mark commit together. Returns false when it was already credited.
     */
    public boolean creditFromAdmin(UUID userId, UUID transferId, long amountMinor, String note) {
        if (amountMinor <= 0) throw new IllegalArgumentException("Nothing to add.");
        final String ref = "ac-" + transferId;
        if (entries.findByReference(ref).isPresent()) return false;
        wallets.ensure(userId);
        wallets.credit(userId, amountMinor);
        String text = "From DeenWallet Transfer" + (note == null || note.isBlank() ? "" : " - " + note.trim());
        entries.save(WalletEntry.builder().id(UUID.randomUUID()).userId(userId).kind(TRANSFER_IN).status(COMPLETED).method("ADMIN")
                .amountMinor(amountMinor).feeMinor(0L).reference(ref).note(clip(text)).completedAt(Instant.now()).build());
        return true;
    }

    /** Tells the customer (in-app, push and email) that money was added by DeenWallet Transfer. Call it AFTER the credit has committed. Never throws. */
    public void notifyFromAdmin(UUID userId, long amountMinor, String note) {
        String amt = BigDecimal.valueOf(amountMinor, 2).toPlainString();
        String extra = note == null || note.isBlank() ? "" : " Note: " + note.trim();
        try {
            String msg = "SLE " + amt + " was added to your DeenWallet balance by DeenWallet Transfer." + extra;
            notifications.create(userId, "WALLET_TOPUP", "CREDIT - Money received", msg, null, null);
            push.sendToUser(userId, "CREDIT - Money received", msg, Map.of("type", "WALLET_TOPUP"));
        } catch (RuntimeException ex) {
            log.warn("Could not notify about the money added by an admin to {}: {}", userId, ex.toString());
        }
        emailActivity(userId, "CREDIT: Money received on DeenWallet", "CREDIT - Money received",
                "DeenWallet Transfer added money to your balance.", amountMinor,
                "From DeenWallet Transfer" + (note == null || note.isBlank() ? "" : " - " + note.trim()));
    }

    // Catching up (missed webhooks)
    /** The customer's own recent pending top-ups, checked when they open the wallet so a missed webhook never leaves them waiting. */
    private final java.util.concurrent.ConcurrentHashMap<UUID, Long> lastRefresh = new java.util.concurrent.ConcurrentHashMap<>();

    void refreshPending(UUID userId) {
        // The wallet screen asks often while a payment is waiting: ask the payment provider at most once every 4 seconds per customer.
        long nowMs = System.currentTimeMillis();
        Long last = lastRefresh.get(userId);
        if (last != null && nowMs - last < 4000) return;
        if (lastRefresh.size() > 5000) lastRefresh.clear();
        lastRefresh.put(userId, nowMs);
        List<WalletEntry> pending = entries.findByUserIdAndKindAndStatusAndCreatedAtAfterOrderByCreatedAtDesc(
                userId, TOPUP, PENDING, Instant.now().minus(30, ChronoUnit.MINUTES), PageRequest.of(0, 3));
        for (WalletEntry e : pending) {
            try {
                settle(e, false);
            } catch (RuntimeException ex) {
                log.warn("Wallet top-up {} could not be checked: {}", e.getReference(), ex.toString());
            }
        }
    }

    /** Background catch-up for every customer's pending top-ups. */
    public void reconcilePending() {
        Instant now = Instant.now();
        List<WalletEntry> pending = entries.findByKindAndStatusAndCreatedAtBeforeOrderByCreatedAtAsc(
                TOPUP, PENDING, now.minus(1, ChronoUnit.MINUTES), PageRequest.of(0, 50));
        for (WalletEntry e : pending) {
            try {
                String ref = providerRef(e);
                if (ref == null || ref.isBlank()) {
                    if (e.getCreatedAt().isBefore(now.minus(2, ChronoUnit.HOURS))) {
                        tx.executeWithoutResult(x -> entries.markFailed(e.getId(), "No payment was created"));
                    }
                    continue;
                }
                settle(e, false);
            } catch (RuntimeException ex) {
                log.warn("Wallet top-up {} could not be reconciled: {}", e.getReference(), ex.toString());
            }
        }
    }
}
