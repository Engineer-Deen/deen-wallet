package com.glr.deenwallet.transaction;

import com.glr.deenwallet.email.EmailService;
import com.glr.deenwallet.monime.CreateInternalTransferRequest;
import com.glr.deenwallet.monime.CreatePaymentCodeRequest;
import com.glr.deenwallet.monime.InternalTransferResult;
import com.glr.deenwallet.monime.CreatePayoutRequest;
import com.glr.deenwallet.monime.Money;
import com.glr.deenwallet.monime.MonimeClient;
import com.glr.deenwallet.monime.MonimeProperties;
import com.glr.deenwallet.monime.PaymentCodeResult;
import com.glr.deenwallet.monime.PayoutResult;
import com.glr.deenwallet.monime.ProviderKycResult;
import com.glr.deenwallet.notification.AdminAlertService;
import com.glr.deenwallet.notification.NotificationService;
import com.glr.deenwallet.recipient.SavedRecipient;
import com.glr.deenwallet.recipient.SavedRecipientRepository;
import com.glr.deenwallet.recipient.SavedRecipientType;
import com.glr.deenwallet.notification.PushNotificationService;
import com.glr.deenwallet.config.ProviderConfig;
import com.glr.deenwallet.user.User;
import com.glr.deenwallet.user.UserRepository;
import com.glr.deenwallet.waec.WaecFulfillmentService;
import com.glr.deenwallet.waec.WaecPinService;
import com.glr.deenwallet.waec.WaecPricing;
import com.glr.deenwallet.waec.WaecPurchaseRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Core of the money flow for customer transfers (mobile money, bank, WAEC pins, payment links, withdrawals):
 * starting a transfer, confirming payment, paying out, failed payout recovery and refunds. Amounts are in minor
 * units (100 = SLE 1.00). Used by the customer and admin controllers, the webhooks and the schedulers.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TransactionService {

    private static final Duration PAYMENT_CODE_TTL = Duration.ofMinutes(10);
    /** A user's history screen shows at most this many of their newest transactions. */
    private static final int MAX_USER_TRANSACTIONS = 200;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String CODE_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";

    private final TransactionRepository transactionRepository;
    private final MonimeClient monimeClient;
    private final SmsSender smsSender;
    private final MonimeProperties monimeProperties;
    private final EmailService emailService;
    private final UserRepository userRepository;
    private final PushNotificationService pushNotificationService;
    private final NotificationService notificationService;
    private final AdminAlertService adminAlerts;
    private final TransactionTemplate transactionTemplate;
    private final BankTransferService bankTransferService;
    private final SavedRecipientRepository savedRecipientRepository;
    private final ProviderConfig providerConfig;
    private final PayoutRecoveryActionRepository recoveryActions;
    private final WaecPinService waecPinService;
    private final WaecFulfillmentService waecFulfillmentService;
    private final WaecPricing waecPricing;
    private final com.glr.deenwallet.kyc.KycLimitService kycLimits;
    private final com.glr.deenwallet.safety.MoneySafetyService safety;
    private final com.glr.deenwallet.userwallet.UserWalletService userWallet;
    private final com.glr.deenwallet.userwallet.WalletSweepService sweeps;
    private final com.glr.deenwallet.agent.BusinessDepositSettlement businessSettlement;

    // Abuse and velocity limits for starting transfers. The daily cap is in minor units.
    private static final int MAX_PENDING_PER_USER = 3;
    private static final int MAX_INITIATIONS_PER_HOUR = 20;
    private static final long MAX_DAILY_AMOUNT_MINOR = 20_000_000L; // SLE 200,000.00 per rolling 24h
    private static final Duration DUPLICATE_WINDOW = Duration.ofSeconds(120);
    /** Extra time after the 10-minute code lifetime before an unpaid row may be cancelled. */
    private static final Duration EXPIRY_GRACE = Duration.ofMinutes(5);
    /** How long a hosted bank / card checkout page stays payable. */
    private static final Duration CHECKOUT_TTL = Duration.ofMinutes(10);
    /** Per-user striped locks: close the double-tap race on a single instance. */
    private static final Object[] USER_LOCKS = new Object[64];
    static { for (int i = 0; i < USER_LOCKS.length; i++) USER_LOCKS[i] = new Object(); }
    private static Object userLock(UUID id) { return USER_LOCKS[id.hashCode() & 63]; }

    private void requireUsableUser(UUID userId) {
        safety.requireOpenForCustomers();
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new IllegalArgumentException("User not found"));
        if (!user.isActive()) throw new IllegalStateException("Account is inactive. Please contact support.");
        if (user.isLocked()) throw new IllegalStateException("Account is locked. Please contact support.");
        if (!user.isEmailVerified()) throw new IllegalStateException("Please verify your email first.");
    }

    private void requireKnownProvider(String providerId) {
        var prefixes = providerConfig.getPrefixes();
        if (providerId == null || prefixes == null || !prefixes.containsKey(providerId)) {
            throw new IllegalArgumentException("Unsupported mobile money provider.");
        }
    }

    /**
     * Applies velocity limits and double-tap protection, then inserts the row, all under a
     * per-user lock and one short DB transaction. If an identical unpaid request was created
     * moments ago, that existing row is returned (it already has a payment code) instead of
     * creating a second charge.
     */
    private Transaction saveWithGuards(UUID userId, long minorUnits, String sourcePhone,
                                       TransactionServiceType type, String destPhone, String bankAccount,
                                       Supplier<Transaction> newRow) {
        synchronized (userLock(userId)) {
            return transactionTemplate.execute(status -> {
                Instant now = Instant.now();
                List<Transaction> dups = transactionRepository.findRecentDuplicates(
                        userId, now.minus(DUPLICATE_WINDOW), minorUnits, sourcePhone, type,
                        destPhone == null ? "" : destPhone, bankAccount == null ? "" : bankAccount);
                if (!dups.isEmpty()) {
                    Transaction existing = dups.get(0);
                    if (existing.getMonimePaymentCodeId() == null) {
                        throw new TooManyRequestsException("Your previous request is still being processed. Please wait a moment.");
                    }
                    return existing; // idempotent replay: caller sees a payment code and returns it
                }
                // KYC daily limits (email-only customers: small caps; ID-verified: higher cap; WAEC pins count too)
                kycLimits.enforce(userId, type, minorUnits);
                if (transactionRepository.countByUserIdAndStatus(userId, TransactionStatus.AWAITING_PAYMENT) >= MAX_PENDING_PER_USER) {
                    throw new TooManyRequestsException("You have too many unpaid transfers. Complete them or wait up to 15 minutes for them to expire.");
                }
                if (transactionRepository.countByUserIdSince(userId, now.minus(Duration.ofHours(1))) >= MAX_INITIATIONS_PER_HOUR) {
                    throw new TooManyRequestsException("Too many transfer attempts. Please try again later.");
                }
                if (transactionRepository.sumAmountByUserIdSince(userId, now.minus(Duration.ofHours(24))) + minorUnits > MAX_DAILY_AMOUNT_MINOR) {
                    throw new IllegalArgumentException("Daily transfer limit reached. Please try again tomorrow.");
                }
                return transactionRepository.save(newRow.get());
            });
        }
    }

    public String generateTransactionCode() {
        String date = java.time.LocalDate.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd"));
        // Always the same shape and length: DW- + 8 digits (date) + - + 8 random characters = 20 characters.
        // Each code is checked against the existing ones first, so two transfers can never share a reference.
        String code = null;
        for (int attempt = 0; attempt < 12; attempt++) {
            code = "DW-" + date + "-" + generateRandomString(8);
            if (transactionRepository.findByTransactionCodeIgnoreCase(code).isEmpty()) return code;
        }
        throw new IllegalStateException("Could not create a unique transfer reference. Please try again.");
    }

    private String generateRandomString(int length) {
        StringBuilder sb = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            sb.append(CODE_CHARS.charAt(RANDOM.nextInt(CODE_CHARS.length())));
        }
        return sb.toString();
    }

    /**
     * Starts a mobile money transfer. Deliberately NOT @Transactional: the two Monime calls are slow network I/O,
     * and holding a database connection (the pool is small) for the whole round trip could starve login, listing
     * and polling for everyone. Each database step below is its own short transaction.
     */
    public TransactionResponse initiate(UUID userId, InitiateTransactionRequest request, String idempotencyKey) {
        return initiate(userId, request, idempotencyKey, false);
    }

    /** Same transfer, paid from the customer's DeenWallet balance instead of a phone number. */
    public TransactionResponse initiateFromWallet(UUID userId, InitiateTransactionRequest request) {
        requireWalletSpending();
        request.setSourceProviderId(WALLET_PROVIDER);
        request.setSourcePhone(WALLET_MARKER);
        return initiate(userId, request, null, true);
    }

    private TransactionResponse initiate(UUID userId, InitiateTransactionRequest request, String idempotencyKey, boolean wallet) {
        requireUsableUser(userId);
        if (!wallet) {   // paid with a USSD code that any Orange Money / Africell Money number can dial: nobody is asked for a number
            request.setSourceProviderId(PAYER_UNKNOWN_PROVIDER);
            request.setSourcePhone(PAYER_UNKNOWN_PHONE);
        }
        requireKnownProvider(request.getDestinationProviderId());

        // 1) Provider name lookup: network only, no DB connection held.
        ProviderKycResult kyc = monimeClient.getProviderKyc(
                request.getDestinationProviderId(), request.getDestinationPhone());
        if (wallet && (kyc == null || kyc.account() == null)) {
            // Money is taken from the balance at once, so the number must be known to exist before anything is taken.
            throw new IllegalArgumentException("We could not verify that mobile money number. Please check it and try again.");
        }

        long minorUnits = toMinorUnits(request.getAmount());
        ConversionFee fee = wallet ? walletFee(ConversionFee.calculate(minorUnits)) : ConversionFee.calculate(minorUnits);
        Money collectAmount = new Money("SLE", fee.totalChargedValue());
        String transactionCode = generateTransactionCode();

        // 2) Short transaction: persist the row (its id is assigned here).
        Transaction saved = saveWithGuards(userId, minorUnits, request.getSourcePhone(),
                TransactionServiceType.MOBILE_MONEY, request.getDestinationPhone(), null, () ->
                        Transaction.builder()
                                .userId(userId)
                                .recipientId(request.getRecipientId())
                                .amountCurrency("SLE")
                                .amountValue(minorUnits)
                                .feeValue(fee.feeValue())
                                .monimeDepositFeeValue(fee.monimeDepositFeeValue())
                                .deenWalletFeeValue(fee.deenWalletFeeValue())
                                .monimeWithdrawalFeeValue(fee.monimeWithdrawalFeeValue())
                                .totalChargedValue(fee.totalChargedValue())
                                .sourceProviderId(request.getSourceProviderId())
                                .sourcePhone(request.getSourcePhone())
                                .serviceType(TransactionServiceType.MOBILE_MONEY)
                                .destinationProviderId(request.getDestinationProviderId())
                                .destinationPhone(request.getDestinationPhone())
                                .destinationHolderName(kyc != null && kyc.account() != null ? kyc.account().holderName() : null)
                                .status(TransactionStatus.AWAITING_PAYMENT)
                                .smsSent(false)
                                .transactionCode(transactionCode)
                                .build());
        if (saved.getMonimePaymentCodeId() != null) return TransactionResponse.from(saved); // idempotent replay
        if (wallet) return payFromWallet(saved);
        final UUID transactionId = saved.getId();

        // 3) Payment code creation: network only. If it fails, remove the row so a failed
        //    initiation leaves nothing behind (same outcome as the old single transaction).
        final PaymentCodeResult paymentCode;
        try {
            paymentCode = monimeClient.createPaymentCode(CreatePaymentCodeRequest.oneTime(
                    "Money transfer",
                    collectAmount,
                    null,
                    transactionId.toString()), "paycode-" + transactionId);
        } catch (RuntimeException e) {
            transactionTemplate.executeWithoutResult(status -> transactionRepository.deleteById(transactionId));
            throw e;
        }

        // 4) Short transaction: attach the payment code to the row.
        Transaction result = transactionTemplate.execute(status -> {
            Transaction t = transactionRepository.findById(transactionId)
                    .orElseThrow(() -> new IllegalStateException("Transaction disappeared during initiation"));
            if (paymentCode != null) {
                t.setMonimePaymentCodeId(paymentCode.id());
                t.setMonimeUssdCode(paymentCode.ussdCode());
            }
            return t; // dirty-checked and flushed at commit
        });

        return TransactionResponse.from(result);
    }

    /**
     * Starts a Bank Transfer using the same funding/payment-code mechanism as the
     * existing Mobile Money conversion flow. The bank payout is deliberately NOT
     * created here; it is created only after Monime reports payment_code.processed.
     */
    public TransactionResponse initiateBankTransfer(UUID userId, BankTransferRequest request) {
        return initiateBankTransfer(userId, request, false);
    }

    /** Same bank transfer, paid from the customer's DeenWallet balance instead of a phone number. */
    public TransactionResponse initiateBankTransferFromWallet(UUID userId, BankTransferRequest request) {
        requireWalletSpending();
        request.setSourceProviderId(WALLET_PROVIDER);
        request.setSourcePhone(WALLET_MARKER);
        return initiateBankTransfer(userId, request, true);
    }

    private TransactionResponse initiateBankTransfer(UUID userId, BankTransferRequest request, boolean wallet) {
        requireUsableUser(userId);
        if (!wallet) {   // paid with a USSD code that any Orange Money / Africell Money number can dial: nobody is asked for a number
            request.setSourceProviderId(PAYER_UNKNOWN_PROVIDER);
            request.setSourcePhone(PAYER_UNKNOWN_PHONE);
        }
        String accountNumber = BankTransferService.normalizeAccountNumber(request.getBankAccountNumber());
        var bank = bankTransferService.findAvailableBank(request.getBankProviderId());
        String holderName;
        boolean kycVerified;

        if (request.getRecipientId() != null) {
            SavedRecipient recipient = savedRecipientRepository.findById(request.getRecipientId())
                    .orElseThrow(() -> new IllegalArgumentException("Bank recipient not found."));
            if (!recipient.getUserId().equals(userId)) {
                throw new IllegalArgumentException("You do not have access to this bank recipient.");
            }
            if (recipient.getRecipientType() != SavedRecipientType.BANK) {
                throw new IllegalArgumentException("The selected recipient is not a bank recipient.");
            }
            if (!recipient.isBankKycVerified()
                    || recipient.getBankProviderId() == null
                    || !recipient.getBankProviderId().equals(bank.providerId())
                    || recipient.getBankAccountNumber() == null
                    || !recipient.getBankAccountNumber().equals(accountNumber)
                    || recipient.getBankHolderName() == null
                    || recipient.getBankHolderName().isBlank()) {
                throw new IllegalArgumentException("The selected bank recipient is no longer valid. Please add it again.");
            }
            holderName = recipient.getBankHolderName();
            kycVerified = true;
        } else {
            var verification = bankTransferService.verifyAccount(userId, bank.providerId(), accountNumber);
            if (!verification.verified()) {
                throw new IllegalArgumentException(verification.message());
            }
            holderName = verification.holderName();
            kycVerified = verification.verified();
        }

        long minorUnits = toMinorUnits(request.getAmount());
        ConversionFee fee = wallet ? walletFee(ConversionFee.calculate(minorUnits)) : ConversionFee.calculate(minorUnits);
        Money collectAmount = new Money("SLE", fee.totalChargedValue());
        String transactionCode = generateTransactionCode();

        Transaction saved = saveWithGuards(userId, minorUnits, request.getSourcePhone(),
                TransactionServiceType.BANK_TRANSFER, null, accountNumber, () ->
                        Transaction.builder()
                                .userId(userId)
                                .recipientId(request.getRecipientId())
                                .amountCurrency("SLE")
                                .amountValue(minorUnits)
                                .feeValue(fee.feeValue())
                                .monimeDepositFeeValue(fee.monimeDepositFeeValue())
                                .deenWalletFeeValue(fee.deenWalletFeeValue())
                                .monimeWithdrawalFeeValue(fee.monimeWithdrawalFeeValue())
                                .totalChargedValue(fee.totalChargedValue())
                                .sourceProviderId(request.getSourceProviderId())
                                .sourcePhone(request.getSourcePhone())
                                .serviceType(TransactionServiceType.BANK_TRANSFER)
                                .destinationProviderId(null)
                                .destinationPhone(null)
                                .destinationBankProviderId(bank.providerId())
                                .destinationBankName(bank.name())
                                .destinationBankAccountNumber(accountNumber)
                                .destinationBankHolderName(holderName)
                                .destinationBankKycVerified(kycVerified)
                                .destinationHolderName(holderName)
                                .status(TransactionStatus.AWAITING_PAYMENT)
                                .smsSent(false)
                                .transactionCode(transactionCode)
                                .build());
        if (saved.getMonimePaymentCodeId() != null) return TransactionResponse.from(saved); // idempotent replay
        if (wallet) return payFromWallet(saved);
        final UUID transactionId = saved.getId();

        final PaymentCodeResult paymentCode;
        try {
            // No paying number and no provider is set, so the code can be dialled from any Orange Money or Africell Money number.
            paymentCode = monimeClient.createPaymentCode(CreatePaymentCodeRequest.oneTime(
                    "Bank transfer",
                    collectAmount,
                    null,
                    transactionId.toString()), "paycode-" + transactionId);
        } catch (RuntimeException e) {
            transactionTemplate.executeWithoutResult(status -> transactionRepository.deleteById(transactionId));
            throw e;
        }

        Transaction result = transactionTemplate.execute(status -> {
            Transaction t = transactionRepository.findById(transactionId)
                    .orElseThrow(() -> new IllegalStateException("Transaction disappeared during initiation"));
            if (paymentCode == null || paymentCode.id() == null || paymentCode.id().isBlank()) {
                throw new IllegalStateException("Monime did not return a payment code.");
            }
            t.setMonimePaymentCodeId(paymentCode.id());
            t.setMonimeUssdCode(paymentCode.ussdCode());
            return t;
        });

        return TransactionResponse.from(result);
    }

    /**
     * Starts a WAEC Result Pin purchase with the same funding mechanism as a bank transfer: the pins are
     * reserved first (so nobody pays for stock that is not there), then a Monime payment code is created.
     * Nothing is sold and nothing is emailed here; that happens only after Monime reports
     * payment_code.processed (see completeWaecPurchase).
     */
    public TransactionResponse initiateWaecPurchase(UUID userId, WaecPurchaseRequest request) {
        return initiateWaecPurchase(userId, request, false);
    }

    /** Same pin purchase, paid from the customer's DeenWallet balance instead of a phone number. */
    public TransactionResponse initiateWaecPurchaseFromWallet(UUID userId, WaecPurchaseRequest request) {
        requireWalletSpending();
        request.setSourceProviderId(WALLET_PROVIDER);
        request.setSourcePhone(WALLET_MARKER);
        return initiateWaecPurchase(userId, request, true);
    }

    private TransactionResponse initiateWaecPurchase(UUID userId, WaecPurchaseRequest request, boolean wallet) {
        requireUsableUser(userId);
        if (!wallet) {   // paid with a USSD code that any Orange Money / Africell Money number can dial: nobody is asked for a number
            request.setSourceProviderId(PAYER_UNKNOWN_PROVIDER);
            request.setSourcePhone(PAYER_UNKNOWN_PHONE);
        }
        if (request.getDeliveryChannel() != null && !request.getDeliveryChannel().isBlank()
                && !"EMAIL".equalsIgnoreCase(request.getDeliveryChannel())) {
            throw new IllegalArgumentException("Delivery by phone number is coming soon. Please use email.");
        }
        int quantity = waecPricing.requireQuantity(request.getQuantity());
        User buyer = userRepository.findById(userId)
                .orElseThrow(() -> new IllegalArgumentException("User not found"));
        String deliveryEmail = waecPricing.resolveDeliveryEmail(request.getDeliveryEmail(), buyer.getEmail());
        WaecPricing.Quote quote = wallet ? waecPricing.walletQuote(quantity) : waecPricing.quote(quantity);   // from the balance: the pin price only

        if (!waecPinService.isOperational()) {
            throw new IllegalStateException("WAEC pin sales are temporarily unavailable. Please try again later.");
        }
        if (waecPinService.availableCount() < quantity) {
            throw new IllegalStateException("Not enough WAEC pins in stock right now. Please try again later.");
        }
        String waecAccount = monimeProperties.waecFinancialAccountId();
        if (!wallet && (waecAccount == null || waecAccount.isBlank())) {   // WAEC money must never be collected into the main account
            safety.alertOnce("waec-unset:" + java.time.LocalDate.now(), "WAEC_ACCOUNT_MISSING", "WAEC account is not set up",
                    "WAEC pin payments are paused because MONIME_WAEC_FINANCIAL_ACCOUNT_ID is empty on the server. Set it to the WAEC account id and restart.");
            throw new IllegalStateException("WAEC pin sales are temporarily unavailable. Please try again later.");
        }

        Money collectAmount = new Money("SLE", quote.totalMinor());
        String transactionCode = generateTransactionCode();

        Transaction saved = saveWithGuards(userId, quote.amountMinor(), request.getSourcePhone(),
                TransactionServiceType.WAEC_RESULT_PIN, null, null, () ->
                        Transaction.builder()
                                .userId(userId)
                                .amountCurrency("SLE")
                                .amountValue(quote.amountMinor())
                                .feeValue(quote.feeMinor())
                                .monimeDepositFeeValue(0L)
                                .deenWalletFeeValue(quote.feeMinor())
                                .monimeWithdrawalFeeValue(0L)
                                .totalChargedValue(quote.totalMinor())
                                .sourceProviderId(request.getSourceProviderId())
                                .sourcePhone(request.getSourcePhone())
                                .serviceType(TransactionServiceType.WAEC_RESULT_PIN)
                                .destinationBankKycVerified(false)
                                .status(TransactionStatus.AWAITING_PAYMENT)
                                .smsSent(false)
                                .transactionCode(transactionCode)
                                .build());
        if (saved.getMonimePaymentCodeId() != null) return TransactionResponse.from(saved); // idempotent replay
        final UUID transactionId = saved.getId();

        try {
            transactionTemplate.executeWithoutResult(st ->
                    waecPinService.reserveForTransaction(saved, quantity, deliveryEmail, quote));
        } catch (RuntimeException e) {
            transactionTemplate.executeWithoutResult(st -> transactionRepository.deleteById(transactionId));
            throw e;
        }

        if (wallet) return payFromWallet(saved);

        final PaymentCodeResult paymentCode;
        try {
            // WAEC pin money is collected into its own Monime account (when one is configured).
            paymentCode = monimeClient.createPaymentCode(CreatePaymentCodeRequest.oneTime(
                    "WAEC result pin",
                    collectAmount,
                    null,
                    transactionId.toString()).withFinancialAccount(monimeProperties.waecFinancialAccountId()),
                    "paycode-" + transactionId);
        } catch (RuntimeException e) {
            transactionTemplate.executeWithoutResult(st -> {
                Transaction current = transactionRepository.findById(transactionId).orElse(null);
                // Never delete a purchase that already holds a payment code: that code could be paid.
                if (current != null && current.getMonimePaymentCodeId() == null) {
                    waecPinService.deleteOrderAndRelease(transactionId);
                    transactionRepository.deleteById(transactionId);
                }
            });
            throw e;
        }

        Transaction result = transactionTemplate.execute(status -> {
            Transaction t = transactionRepository.findById(transactionId)
                    .orElseThrow(() -> new IllegalStateException("Transaction disappeared during initiation"));
            if (paymentCode == null || paymentCode.id() == null || paymentCode.id().isBlank()) {
                throw new IllegalStateException("Monime did not return a payment code.");
            }
            t.setMonimePaymentCodeId(paymentCode.id());
            t.setMonimeUssdCode(paymentCode.ussdCode());
            return t;
        });

        return TransactionResponse.from(result);
    }

    /**
     * Payment confirmed for a WAEC purchase: sell the reserved pins, notify and email the buyer, then
     * mark the transaction COMPLETED. If stock vanished (late payment after a release), the row goes to
     * PAYOUT_FAILED so an admin can resend or refund; the customer's money is never silently kept.
     * Runs inside the caller's transaction.
     */
    private void completeWaecPurchase(Transaction transaction) {
        WaecFulfillmentService.Outcome outcome = waecFulfillmentService.fulfill(transaction);
        if (outcome == WaecFulfillmentService.Outcome.OUT_OF_STOCK) {
            moveToPayoutFailed(transaction,
                    "The WAEC service is temporarily unavailable. Your payment is safe: support will send your pin or refund you.");
            return;
        }
        transaction.setStatus(TransactionStatus.COMPLETED);
        transactionRepository.save(transaction);
        if (isWalletFunded(transaction)) {   // bought from the balance: the pin money goes to the WAEC account, any fee to the main account
            sweeps.accrue("waec-" + transaction.getId(), com.glr.deenwallet.userwallet.WalletSweepService.WAEC, transaction.getAmountValue(), "WAEC result pin");
            sweeps.accrue("waecfee-" + transaction.getId(), com.glr.deenwallet.userwallet.WalletSweepService.MAIN, transaction.getFeeValue(), "WAEC pin fee");
        }
    }

    /**
     * A payment link that pays into the owner's DeenWallet balance: the money already sits in the wallet account, so there is no payout.
     * Credits the balance and finishes the payment. Runs inside the caller's transaction (credit and "completed" commit together).
     */
    private void completeWalletReceive(Transaction transaction) {
        String from = transaction.getPayerName() == null || transaction.getPayerName().isBlank() ? "" : " from " + transaction.getPayerName().trim();
        boolean first = userWallet.creditFromLink(transaction.getUserId(), transaction.getId(), transaction.getAmountValue(), "Payment link" + from);
        transaction.setStatus(TransactionStatus.COMPLETED);
        transactionRepository.save(transaction);
        sweeps.accrue("wlfee-" + transaction.getId(), com.glr.deenwallet.userwallet.WalletSweepService.MAIN, ownFee(transaction), "Payment link fee");   // the payer paid 2% on top: 1% is Monime's collection fee, only DeenWallet's 1% is ours
        if (first) notifyLinkReceived(transaction);
    }

    public List<Transaction> listForUser(UUID userId) {
        return transactionRepository.findRecentByUserId(userId, PageRequest.of(0, MAX_USER_TRANSACTIONS));
    }

    public Transaction getForUser(UUID userId, UUID transactionId) {
        Transaction transaction = transactionRepository.findById(transactionId)
                .orElseThrow(() -> new IllegalArgumentException("Transaction not found"));

        if (!transaction.getUserId().equals(userId)) {
            throw new IllegalArgumentException("You do not have access to this transaction");
        }

        if (transaction.getStatus() == TransactionStatus.PAYING_OUT && transaction.getMonimePayoutId() != null) {
            nudgePayoutCheck(transaction.getMonimePayoutId());
        }
        if (isCheckoutWithdrawal(transaction.getSourcePhone())) nudgeCheckoutPayment(transaction);   // Withdraw from Bank: notice the payment without waiting for a webhook
        return transaction;
    }

    private static final java.util.concurrent.ExecutorService PAYOUT_NUDGE_POOL = java.util.concurrent.Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "payout-quick-check");
        t.setDaemon(true);
        return t;
    });
    private static final java.util.concurrent.ConcurrentHashMap<String, Long> PAYOUT_NUDGED = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * While the customer is watching a transfer that is being sent out, ask the payment provider about the payout
     * (at most once every 2 seconds per payout, in the background) so "Delivered" shows within seconds even when the
     * provider's notice is late. It uses the same safe check as the 2-minute catch-up job.
     */
    private void nudgePayoutCheck(String payoutId) {
        long now = System.currentTimeMillis();
        if (PAYOUT_NUDGED.size() > 2000) PAYOUT_NUDGED.clear();
        Long last = PAYOUT_NUDGED.get(payoutId);
        if (last != null && now - last < 2000) return;
        PAYOUT_NUDGED.put(payoutId, now);
        try {
            PAYOUT_NUDGE_POOL.execute(() -> {
                try {
                    reconcilePayout(payoutId);
                } catch (RuntimeException e) {
                    log.debug("Quick payout check for {} failed: {}", payoutId, e.toString());
                }
            });
        } catch (RuntimeException e) {
            log.debug("Quick payout check could not be queued: {}", e.toString());
        }
    }

    // Payment links: a guest pays a link and the row is an ordinary transaction owned by the link's owner, so the
    // existing flow (payment confirmation, payout, reconciliation, refunds, failed-payout tools) applies unchanged.
    private static final int MAX_AWAITING_PER_LINK = 10;
    private static final int MAX_AWAITING_PER_PAYER = 3;

    /**
     * Starts one guest payment: saves the row, asks the payment provider for a one-time USSD code that any Orange Money or
     * Africell Money number can dial, and returns the row with the code. Deliberately not @Transactional (the provider call is slow network I/O).
     */
    public Transaction initiateForPaymentLink(PaymentLinkPayment p) {
        requireUsableUser(p.ownerId());
        if (p.wallet() && !userWallet.canSpend()) throw new IllegalStateException("Getting paid into a DeenWallet balance is not available right now.");
        final TransactionServiceType type = p.wallet() ? TransactionServiceType.WALLET_RECEIVE
                : p.bank() ? TransactionServiceType.BANK_TRANSFER : TransactionServiceType.MOBILE_MONEY;
        final long minorUnits = p.amountMinor();
        if (minorUnits < 100) throw new IllegalArgumentException("Amount must be at least 1.00");
        final ConversionFee fee = ConversionFee.linkMobile(minorUnits, p.wallet());   // USSD / mobile money on a link: the link fee parts (card pays the transfer fee parts)
        final Money collectAmount = new Money("SLE", fee.totalChargedValue());
        final String transactionCode = generateTransactionCode();

        final Transaction saved;
        synchronized (userLock(p.ownerId())) {
            saved = transactionTemplate.execute(status -> {
                Instant now = Instant.now();
                List<Transaction> dups = transactionRepository.findRecentLinkDuplicates(
                        p.requestId(), p.payerPhone(), minorUnits, now.minus(DUPLICATE_WINDOW));
                if (!dups.isEmpty()) {
                    Transaction existing = dups.get(0);
                    if (existing.getMonimePaymentCodeId() == null) {
                        throw new TooManyRequestsException("Your previous attempt is still being set up. Please wait a moment.");
                    }
                    return existing;   // double tap: show the same payment code again
                }
                try {
                    kycLimits.enforce(p.ownerId(), type, minorUnits);
                } catch (com.glr.deenwallet.kyc.KycLimitExceededException e) {
                    safety.alertOnce("linklimit:" + p.ownerId() + ":" + java.time.LocalDate.now(), "PAYMENT_LINK_LIMIT",
                            "Payment link at its daily limit", "A payment to one of your links was stopped because it is above your daily limit. "
                                    + e.getMessage());
                    notifyLinkLimitOwner(p.ownerId(), e.getMessage());
                    throw new IllegalStateException("This payment link has reached its limit for today. Please try again tomorrow.");
                }
                if (transactionRepository.countLinkAwaitingSince(p.requestId(), now.minus(Duration.ofMinutes(15))) >= MAX_AWAITING_PER_LINK) {
                    throw new TooManyRequestsException("This payment link is very busy right now. Please try again in a few minutes.");
                }
                if (transactionRepository.countLinkAwaitingForPayerSince(p.payerPhone(), now.minus(Duration.ofMinutes(15))) >= MAX_AWAITING_PER_PAYER) {
                    throw new TooManyRequestsException("You have too many unpaid payments. Finish them or wait a few minutes.");
                }
                return transactionRepository.save(Transaction.builder()
                        .userId(p.ownerId())
                        .paymentRequestId(p.requestId())
                        .payerName(p.payerName())
                        .amountCurrency("SLE")
                        .amountValue(minorUnits)
                        .feeValue(fee.feeValue())
                        .monimeDepositFeeValue(fee.monimeDepositFeeValue())
                        .deenWalletFeeValue(fee.deenWalletFeeValue())
                        .monimeWithdrawalFeeValue(fee.monimeWithdrawalFeeValue())
                        .totalChargedValue(fee.totalChargedValue())
                        .sourceProviderId(p.payerProviderId())
                        .sourcePhone(p.payerPhone())
                        .serviceType(type)
                        .destinationProviderId(p.bank() || p.wallet() ? null : p.destProviderId())
                        .destinationPhone(p.bank() || p.wallet() ? null : p.destAccount())
                        .destinationBankProviderId(p.bank() ? p.destProviderId() : null)
                        .destinationBankName(p.bank() ? p.destBankName() : null)
                        .destinationBankAccountNumber(p.bank() ? p.destAccount() : null)
                        .destinationBankHolderName(p.bank() ? p.destHolderName() : null)
                        .destinationBankKycVerified(p.bank())
                        .destinationHolderName(p.destHolderName())
                        .status(TransactionStatus.AWAITING_PAYMENT)
                        .smsSent(false)
                        .transactionCode(transactionCode)
                        .build());
            });
        }
        return attachPaymentCode(saved, collectAmount, p.wallet());
    }

    /** Asks the payment provider for the one-time code of a saved link payment and saves it on the row. */
    private Transaction attachPaymentCode(Transaction saved, Money collectAmount, boolean toWallet) {
        if (saved.getMonimePaymentCodeId() != null) return saved;   // replay
        final UUID transactionId = saved.getId();

        final PaymentCodeResult paymentCode;
        try {
            paymentCode = monimeClient.createPaymentCode(CreatePaymentCodeRequest.oneTime(
                    "Payment link",
                    collectAmount,
                    null,   // p.payerPhone() is only this guest's key, never a number to restrict the code to
                    transactionId.toString()).withFinancialAccount(toWallet ? userWallet.walletAccountId() : null),   // a balance link settles into the wallet account
                    "paycode-" + transactionId);
        } catch (RuntimeException e) {
            transactionTemplate.executeWithoutResult(status -> transactionRepository.deleteById(transactionId));
            throw e;
        }
        return transactionTemplate.execute(status -> {
            Transaction t = transactionRepository.findById(transactionId)
                    .orElseThrow(() -> new IllegalStateException("Transaction disappeared during initiation"));
            if (paymentCode == null || paymentCode.id() == null || paymentCode.id().isBlank()) {
                throw new IllegalStateException("The payment provider did not return a payment code.");
            }
            t.setMonimePaymentCodeId(paymentCode.id());
            t.setMonimeUssdCode(paymentCode.ussdCode());
            return transactionRepository.save(t);
        });
    }

    /**
     * Starts one customer payment for a partner deposit (Partner API). The customer pays exactly the deposit amount; the partner fee is taken out of
     * what the business wallet receives. Like a wallet payment link: the money lands in the wallet account and the business wallet is credited
     * when the payment is confirmed. Not @Transactional (the provider call is slow network I/O).
     */
    public Transaction initiateForBusinessDeposit(BusinessDepositPayment p) {
        requireUsableUser(p.businessUserId());
        if (!userWallet.canSpend()) throw new IllegalStateException("This payment is not available right now.");
        final long minorUnits = p.amountMinor();
        if (minorUnits < 100) throw new IllegalArgumentException("Amount must be at least 1.00");
        final long customerFee = p.customerFeeMinor();
        final long ownPart = p.dwOwnFeeMinor();
        if (customerFee < 0 || ownPart < 0 || customerFee > minorUnits) throw new IllegalStateException("This payment is not available right now.");
        final Money collectAmount = new Money("SLE", minorUnits + customerFee);   // the customer pays the amount plus the fee on top
        final String transactionCode = generateTransactionCode();

        final Transaction saved;
        synchronized (userLock(p.businessUserId())) {
            saved = transactionTemplate.execute(status -> {
                Instant now = Instant.now();
                List<Transaction> dups = transactionRepository.findRecentLinkDuplicates(
                        p.requestId(), p.payerPhone(), minorUnits, now.minus(DUPLICATE_WINDOW));
                if (!dups.isEmpty()) {
                    Transaction existing = dups.get(0);
                    if (existing.getMonimePaymentCodeId() == null) {
                        throw new TooManyRequestsException("Your previous attempt is still being set up. Please wait a moment.");
                    }
                    return existing;   // double tap: show the same payment code again
                }
                if (transactionRepository.countLinkAwaitingSince(p.requestId(), now.minus(Duration.ofMinutes(15))) >= MAX_AWAITING_PER_LINK) {
                    throw new TooManyRequestsException("This payment is very busy right now. Please try again in a few minutes.");
                }
                if (transactionRepository.countLinkAwaitingForPayerSince(p.payerPhone(), now.minus(Duration.ofMinutes(15))) >= MAX_AWAITING_PER_PAYER) {
                    throw new TooManyRequestsException("You have too many unpaid payments. Finish them or wait a few minutes.");
                }
                return transactionRepository.save(Transaction.builder()
                        .userId(p.businessUserId())
                        .paymentRequestId(p.requestId())
                        .payerName(p.payerName())
                        .amountCurrency("SLE")
                        .amountValue(minorUnits)
                        .feeValue(customerFee)
                        .monimeDepositFeeValue(p.monimeFeeMinor())
                        .deenWalletFeeValue(ownPart)
                        .monimeWithdrawalFeeValue(0L)
                        .totalChargedValue(minorUnits + customerFee)
                        .sourceProviderId(PAYER_UNKNOWN_PROVIDER)
                        .sourcePhone(p.payerPhone())
                        .serviceType(TransactionServiceType.BUSINESS_DEPOSIT)
                        .destinationHolderName(p.businessName())
                        .status(TransactionStatus.AWAITING_PAYMENT)
                        .smsSent(false)
                        .transactionCode(transactionCode)
                        .build());
            });
        }
        return attachPaymentCode(saved, collectAmount, true);
    }

    /**
     * A partner deposit was paid: the business wallet is credited (after the partner fee) and the payment is finished. Runs inside the caller's
     * transaction. If the deposit was already settled by another payment, nothing is credited and the payment goes to an admin to refund.
     */
    private void completeBusinessDeposit(Transaction transaction) {
        boolean credited = businessSettlement.settle(transaction.getPaymentRequestId(), transaction.getId(), transaction.getAmountValue(),
                transaction.getFeeValue() == null ? 0L : transaction.getFeeValue(), transaction.getMonimeDepositFeeValue() == null ? 0L : transaction.getMonimeDepositFeeValue(), ownFee(transaction));
        if (!credited) {
            transaction.setStatus(TransactionStatus.NEEDS_REVIEW);
            transactionRepository.save(transaction);
            safety.alertOnce("bizdep:" + transaction.getId(), "BUSINESS_DEPOSIT_REVIEW", "Partner deposit needs a refund",
                    "A payment for a partner deposit (" + transaction.getTransactionCode() + ") could not be credited because the deposit was already paid or the amount did not match. Please refund the customer.");
            return;
        }
        transaction.setStatus(TransactionStatus.COMPLETED);
        transactionRepository.save(transaction);
        long own = ownFee(transaction);   // DeenWallet's own share of the fees; the withdrawal reserve stays in the wallet account
        if (own > 0) sweeps.accrue("wlfee-" + transaction.getId(), com.glr.deenwallet.userwallet.WalletSweepService.MAIN, own, "Partner deposit fee");
    }

    /** Where a card payer's money came from: there is no phone number, so the transfer stores this marker. */
    public static final String CARD_MARKER = "CARD";

    /** A started card payment: the saved transfer and the provider's checkout page the payer must be sent to. */
    public record CardStart(Transaction transaction, String redirectUrl) {}

    /** Where a "Withdraw from Bank" payer's money came from: their bank, paid on the provider's page (no phone number). */
    public static final String BANK_MARKER = "BANK";

    /** Where a "Withdraw from Card" payer's money came from: their card, paid on the provider's page (no phone number). */
    public static final String CARD_IN_MARKER = "CARDIN";

    /** True for transfers funded on the provider's hosted checkout page (bank or card) instead of from a phone number. */
    public static boolean isCheckoutWithdrawal(String sourcePhone) {
        return BANK_MARKER.equals(sourcePhone) || CARD_IN_MARKER.equals(sourcePhone);
    }

    /** Where a wallet-funded transfer's money came from: the customer's DeenWallet balance (no phone number, no provider payment). */
    public static final String WALLET_MARKER = "WALLET";
    /** Saved in refund_destination when a failed payout is to be refunded into the customer's DeenWallet balance automatically. */
    public static final String REFUND_TO_WALLET = "WALLET";
    private static final String WALLET_PROVIDER = "wallet";
    /** Saved before the transfer id in the payment code column of a wallet-funded transfer: the wallet ledger entry is the proof of payment. */
    public static final String WALLET_PREFIX = "wb:";

    public static boolean isWalletFunded(Transaction t) {
        return WALLET_MARKER.equals(t.getSourcePhone());
    }

    /**
     * Saved as the paying number / provider of a payment code that is not tied to one phone (WAEC, bank transfer, payment links).
     * The payment provider only says who paid once the code is paid; recordPayerFromProvider then replaces these with the real
     * number and provider. A payment link saves PAYER_UNKNOWN_PHONE + ":" + a short key of the guest's browser instead, so two
     * guests are never mixed up.
     */
    public static final String PAYER_UNKNOWN_PHONE = "ANY";
    public static final String PAYER_UNKNOWN_PROVIDER = "any";

    public static boolean isPayerUnknown(String phone) {
        return phone != null && (phone.equals(PAYER_UNKNOWN_PHONE) || phone.startsWith(PAYER_UNKNOWN_PHONE + ":"));
    }

    /** A short stable key for one guest on a payment link: their address plus a random id their browser keeps. */
    public static String payerKey(String ip, String deviceKey) {
        try {
            byte[] d = java.security.MessageDigest.getInstance("SHA-256").digest(
                    ((ip == null ? "" : ip) + "|" + (deviceKey == null ? "" : deviceKey)).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return PAYER_UNKNOWN_PHONE + ":" + java.util.HexFormat.of().formatHex(d, 0, 6);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** +232XXXXXXXX from what the provider reports (232..., +232..., 0... or 8 digits), or null when it is not a Sierra Leone number. */
    static String normalizePayerMsisdn(String raw) {
        if (raw == null) return null;
        String d = raw.replaceAll("\\D", "");
        if (d.startsWith("232") && d.length() == 11) d = d.substring(3);
        else if (d.length() == 9 && d.startsWith("0")) d = d.substring(1);
        return d.length() == 8 ? "+232" + d : null;
    }

    /**
     * The payment_code.processed event names the number that paid. Saves it (and its provider) on a transfer made without a
     * paying number, so refunds, receipts and the activity lists show it. A number that is already known is never changed.
     */
    public void recordPayerFromProvider(String paymentCodeId, String providerId, String accountId) {
        String phone = normalizePayerMsisdn(accountId);
        if (phone == null) return;
        String provider = providerId != null && providerId.matches("m1[78]") ? providerId : null;
        transactionTemplate.executeWithoutResult(st ->
                transactionRepository.findByMonimePaymentCodeIdForUpdate(paymentCodeId).ifPresent(t -> {
                    if (!isPayerUnknown(t.getSourcePhone())) return;
                    t.setSourcePhone(phone);
                    if (provider != null) t.setSourceProviderId(provider);
                    transactionRepository.save(t);
                }));
    }

    private void requireWalletSpending() {
        if (!userWallet.canSpend()) {
            throw new IllegalStateException("Paying from your DeenWallet balance is not available right now.");
        }
    }

    /** DeenWallet's own share of the fee (the part that is earned money). The parts paid to Monime are kept by Monime itself. */
    private static long ownFee(Transaction t) {
        Long v = t.getDeenWalletFeeValue();
        return v == null ? 0L : Math.max(0L, v);
    }

    /** Paying from the balance: the 1% collection part was already paid when the money was added, so only the other two parts apply. */
    private static ConversionFee walletFee(ConversionFee f) {
        long fee = f.deenWalletFeeValue() + f.monimeWithdrawalFeeValue();
        return new ConversionFee(f.amountValue(), fee, 0L, f.deenWalletFeeValue(), f.monimeWithdrawalFeeValue(), f.amountValue() + fee);
    }

    /** What a transfer paid from the balance costs for an amount (used by the fee preview). */
    public static ConversionFee walletFeeFor(long amountMinor) {
        return walletFee(ConversionFee.calculate(amountMinor));
    }

    private static String walletNote(Transaction t) {
        if (t.getServiceType() == TransactionServiceType.WAEC_RESULT_PIN) return "WAEC Result Pin";
        if (t.getServiceType() == TransactionServiceType.BANK_TRANSFER) return "Bank transfer to " + recipientLabel(t);
        return "Mobile money to " + recipientLabel(t);
    }

    private void discardUnpaidWalletTransfer(Transaction saved) {
        final UUID id = saved.getId();
        try {
            transactionTemplate.executeWithoutResult(st -> {
                if (userWallet.spendExists(id)) return;   // the money WAS taken (an unclear commit): never delete a paid transfer
                if (saved.getServiceType() == TransactionServiceType.WAEC_RESULT_PIN) waecPinService.deleteOrderAndRelease(id);
                transactionRepository.deleteById(id);
            });
        } catch (RuntimeException e) {
            log.warn("Could not remove the unpaid wallet transfer {}: {}", id, e.toString());
        }
    }

    /**
     * Takes the money from the customer's DeenWallet balance and hands the transfer to the normal payout path. The debit and the
     * "paid" mark (payment code "wb:" + id) commit together; if the balance is too low nothing is taken and the saved row is removed.
     * Not @Transactional on purpose: the payout call is slow network I/O.
     */
    private TransactionResponse payFromWallet(Transaction saved) {
        final UUID id = saved.getId();
        final String note = walletNote(saved);
        boolean paid;
        try {
            paid = Boolean.TRUE.equals(transactionTemplate.execute(st -> {
                if (!userWallet.debitForTransaction(saved.getUserId(), id, saved.getTotalChargedValue(), saved.getFeeValue(), note)) return false;
                Transaction t = transactionRepository.findById(id)
                        .orElseThrow(() -> new IllegalStateException("Transaction disappeared during initiation"));
                t.setMonimePaymentCodeId(WALLET_PREFIX + id);
                transactionRepository.save(t);
                return true;
            }));
        } catch (RuntimeException e) {
            discardUnpaidWalletTransfer(saved);
            throw e;
        }
        if (!paid) {
            discardUnpaidWalletTransfer(saved);
            throw new IllegalArgumentException("Your DeenWallet balance is too low for this. Please add money first.");
        }
        userWallet.notifySpend(saved.getUserId(), saved.getTotalChargedValue(), note);
        try {
            handlePaymentCodeProcessed(WALLET_PREFIX + id);
        } catch (RuntimeException e) {
            // The money is already held and recorded; the scheduler resumes the payout.
            log.warn("Wallet-funded transfer {} will be completed by the scheduler: {}", saved.getTransactionCode(), e.toString());
        }
        return TransactionResponse.from(transactionRepository.findById(id).orElse(saved));
    }

    /** Which provider account a payout is paid from: the wallet account for wallet-funded transfers, the main account otherwise. */
    private String payoutSourceAccount(Transaction t) {
        if (isWalletFunded(t)) {
            String w = userWallet.walletAccountId();
            if (w == null || w.isBlank()) throw new IllegalStateException("The DeenWallet account is not set up; the payout will be retried.");
            return w;
        }
        return monimeProperties.defaultFinancialAccountId();
    }

    /** A started bank withdrawal: the saved transfer and the provider's bank payment page the user must be sent to. */
    public record BankWithdrawStart(Transaction transaction, String redirectUrl) {}

    /**
     * "Withdraw from Bank": the user pays from their bank account on the provider's hosted page and that amount is sent to a mobile money number (the fee is added on top, like Convert Money). It is an ordinary transfer whose
     * source is the BANK marker and whose payment is a provider checkout session ("cs:" + id), so confirmation, payout,
     * retry and reconciliation reuse the existing flow. Not @Transactional on purpose: the provider calls are slow network I/O.
     */
    public BankWithdrawStart initiateBankWithdrawal(UUID userId, String destProviderId, String destPhone,
                                                    java.math.BigDecimal amount, String returnBase) {
        return startCheckoutWithdrawal(BANK_MARKER, "bank", false, userId, destProviderId, destPhone, amount, returnBase);
    }

    /** "Withdraw from Card": same as the bank withdrawal, but the customer pays by card on the provider's page. */
    public BankWithdrawStart initiateCardWithdrawal(UUID userId, String destProviderId, String destPhone,
                                                    java.math.BigDecimal amount, String returnBase) {
        return startCheckoutWithdrawal(CARD_IN_MARKER, "card", true, userId, destProviderId, destPhone, amount, returnBase);
    }

    private static com.glr.deenwallet.monime.CreateCheckoutSessionRequest withdrawalCheckout(
            boolean card, String name, String successUrl, String cancelUrl, String reference, long amountMinor, long feeMinor) {
        return card
                ? com.glr.deenwallet.monime.CreateCheckoutSessionRequest.cardOnly(name, successUrl, cancelUrl, reference, amountMinor, feeMinor)
                : com.glr.deenwallet.monime.CreateCheckoutSessionRequest.bankOnly(name, successUrl, cancelUrl, reference, amountMinor, feeMinor);
    }

    private BankWithdrawStart startCheckoutWithdrawal(String marker, String sourceProvider, boolean card,
                                                      UUID userId, String destProviderId, String destPhone,
                                                    java.math.BigDecimal amount, String returnBase) {
        requireUsableUser(userId);
        requireKnownProvider(destProviderId);

        // Only customers whose KYC identity verification was approved may fund a transfer by bank or card.
        if (!kycLimits.isVerified(userId)) {
            throw new com.glr.deenwallet.kyc.KycRequiredException("Withdraw from " + (card ? "Card" : "Bank")
                    + " is only available after you complete your KYC identity verification. Please verify your identity first.");
        }

        // The money must never be taken for a number that cannot be paid: check the number first (network only).
        ProviderKycResult kyc;
        try {
            kyc = monimeClient.getProviderKyc(destProviderId, destPhone);
        } catch (org.springframework.web.client.RestClientResponseException e) {
            kyc = null;
        }
        if (kyc == null || kyc.account() == null) {
            throw new IllegalArgumentException("We could not verify that mobile money number. Please check it and try again.");
        }

        final long minorUnits = toMinorUnits(amount);
        final ConversionFee fee = ConversionFee.calculate(minorUnits);
        final String transactionCode = generateTransactionCode();
        final String holderName = kyc.account().holderName();

        Transaction saved = saveWithGuards(userId, minorUnits, marker,
                TransactionServiceType.MOBILE_MONEY, destPhone, null, () ->
                        Transaction.builder()
                                .userId(userId)
                                .amountCurrency("SLE")
                                .amountValue(minorUnits)
                                .feeValue(fee.feeValue())
                                .monimeDepositFeeValue(fee.monimeDepositFeeValue())
                                .deenWalletFeeValue(fee.deenWalletFeeValue())
                                .monimeWithdrawalFeeValue(fee.monimeWithdrawalFeeValue())
                                .totalChargedValue(fee.totalChargedValue())
                                .sourceProviderId(sourceProvider)
                                .sourcePhone(marker)
                                .serviceType(TransactionServiceType.MOBILE_MONEY)
                                .destinationProviderId(destProviderId)
                                .destinationPhone(destPhone)
                                .destinationHolderName(holderName)
                                .status(TransactionStatus.AWAITING_PAYMENT)
                                .smsSent(false)
                                .transactionCode(transactionCode)
                                .build());
        final UUID transactionId = saved.getId();
        if (saved.getMonimePaymentCodeId() != null) {
            // Double tap: the same request was just started. Give the same bank payment page back.
            String ref = saved.getMonimePaymentCodeId();
            com.glr.deenwallet.monime.CheckoutSessionResult again = ref.startsWith(com.glr.deenwallet.monime.MonimeClient.CHECKOUT_PREFIX)
                    ? monimeClient.getCheckoutSession(ref.substring(com.glr.deenwallet.monime.MonimeClient.CHECKOUT_PREFIX.length())) : null;
            if (again == null || again.redirectUrl() == null || again.redirectUrl().isBlank()) {
                throw new TooManyRequestsException("Your previous request is still being processed. Please wait a moment.");
            }
            return new BankWithdrawStart(saved, again.redirectUrl());
        }

        final com.glr.deenwallet.monime.CheckoutSessionResult session;
        try {
            session = monimeClient.createCheckoutSession(withdrawalCheckout(card,
                    card ? "Withdraw from Card" : "Withdraw from Bank", returnBase + "?paid=" + transactionId, returnBase + "?cancel=1",
                    transactionId.toString(), minorUnits, fee.totalChargedValue() - minorUnits), "checkout-" + transactionId);
        } catch (org.springframework.web.client.RestClientResponseException | org.springframework.web.client.ResourceAccessException e) {
            log.warn("Bank checkout could not be created for {}: {}", transactionCode, e.getMessage());
            transactionTemplate.executeWithoutResult(status -> transactionRepository.deleteById(transactionId));
            throw new IllegalStateException("Withdraw from Bank is not available right now. Please try again later.");
        } catch (RuntimeException e) {
            transactionTemplate.executeWithoutResult(status -> transactionRepository.deleteById(transactionId));
            throw e;
        }
        if (session == null || session.id() == null || session.id().isBlank() || session.redirectUrl() == null || session.redirectUrl().isBlank()) {
            transactionTemplate.executeWithoutResult(status -> transactionRepository.deleteById(transactionId));
            throw new IllegalStateException("Withdraw from Bank is not available right now. Please try again later.");
        }
        Transaction done = transactionTemplate.execute(status -> {
            Transaction t = transactionRepository.findById(transactionId)
                    .orElseThrow(() -> new IllegalStateException("Transaction disappeared during initiation"));
            t.setMonimePaymentCodeId(com.glr.deenwallet.monime.MonimeClient.CHECKOUT_PREFIX + session.id());
            return transactionRepository.save(t);
        });
        return new BankWithdrawStart(done, session.redirectUrl());
    }

    /**
     * Starts a card payment on a payment link (the payment link page only offers it when CARD_PAYMENTS_ENABLED is on).
     * The row is an ordinary link payment owned by the link's owner. The provider's checkout session id is saved as
     * "cs:" + id in the payment code column, so confirmation, payout, retry and reconciliation reuse the existing flow.
     * Not @Transactional on purpose: the provider call is slow network I/O.
     */
    public CardStart initiateCardForPaymentLink(PaymentLinkPayment p, String returnUrl, String sessionName) {
        requireUsableUser(p.ownerId());
        if (p.wallet() && !userWallet.canSpend()) throw new IllegalStateException("Getting paid into a DeenWallet balance is not available right now.");
        final TransactionServiceType type = p.wallet() ? TransactionServiceType.WALLET_RECEIVE
                : p.bank() ? TransactionServiceType.BANK_TRANSFER : TransactionServiceType.MOBILE_MONEY;
        final long minorUnits = p.amountMinor();
        if (minorUnits < 100) throw new IllegalArgumentException("Amount must be at least 1.00");
        final ConversionFee fee = ConversionFee.calculate(minorUnits);
        final String transactionCode = generateTransactionCode();

        final Transaction saved;
        synchronized (userLock(p.ownerId())) {
            saved = transactionTemplate.execute(status -> {
                Instant now = Instant.now();
                try {
                    kycLimits.enforce(p.ownerId(), type, minorUnits);
                } catch (com.glr.deenwallet.kyc.KycLimitExceededException e) {
                    safety.alertOnce("linklimit:" + p.ownerId() + ":" + java.time.LocalDate.now(), "PAYMENT_LINK_LIMIT",
                            "Payment link at its daily limit", "A payment to one of your links was stopped because it is above your daily limit. "
                                    + e.getMessage());
                    notifyLinkLimitOwner(p.ownerId(), e.getMessage());
                    throw new IllegalStateException("This payment link has reached its limit for today. Please try again tomorrow.");
                }
                if (transactionRepository.countLinkAwaitingSince(p.requestId(), now.minus(Duration.ofMinutes(15))) >= MAX_AWAITING_PER_LINK) {
                    throw new TooManyRequestsException("This payment link is very busy right now. Please try again in a few minutes.");
                }
                // No per-phone checks here: card payers have no phone number (they all share the CARD marker).
                return transactionRepository.save(Transaction.builder()
                        .userId(p.ownerId())
                        .paymentRequestId(p.requestId())
                        .payerName(p.payerName())
                        .amountCurrency("SLE")
                        .amountValue(minorUnits)
                        .feeValue(fee.feeValue())
                        .monimeDepositFeeValue(fee.monimeDepositFeeValue())
                        .deenWalletFeeValue(fee.deenWalletFeeValue())
                        .monimeWithdrawalFeeValue(fee.monimeWithdrawalFeeValue())
                        .totalChargedValue(fee.totalChargedValue())
                        .sourceProviderId("card")
                        .sourcePhone("CARD")
                        .serviceType(type)
                        .destinationProviderId(p.bank() || p.wallet() ? null : p.destProviderId())
                        .destinationPhone(p.bank() || p.wallet() ? null : p.destAccount())
                        .destinationBankProviderId(p.bank() ? p.destProviderId() : null)
                        .destinationBankName(p.bank() ? p.destBankName() : null)
                        .destinationBankAccountNumber(p.bank() ? p.destAccount() : null)
                        .destinationBankHolderName(p.bank() ? p.destHolderName() : null)
                        .destinationBankKycVerified(p.bank())
                        .destinationHolderName(p.destHolderName())
                        .status(TransactionStatus.AWAITING_PAYMENT)
                        .smsSent(false)
                        .transactionCode(transactionCode)
                        .build());
            });
        }
        final UUID transactionId = saved.getId();

        final com.glr.deenwallet.monime.CheckoutSessionResult session;
        try {
            session = monimeClient.createCheckoutSession(com.glr.deenwallet.monime.CreateCheckoutSessionRequest.cardOnly(
                    sessionName, returnUrl + "?paid=" + transactionId, returnUrl + "?cancel=1", transactionId.toString(),
                    minorUnits, fee.totalChargedValue() - minorUnits).toAccount(p.wallet() ? userWallet.walletAccountId() : null),   // a balance link settles into the wallet account
                    "checkout-" + transactionId);
        } catch (org.springframework.web.client.RestClientResponseException | org.springframework.web.client.ResourceAccessException e) {
            log.warn("Card checkout could not be created for link payment {}: {}", transactionCode, e.getMessage());
            transactionTemplate.executeWithoutResult(status -> transactionRepository.deleteById(transactionId));
            throw new IllegalStateException("Card payments are not available right now. Please pay with Orange Money or Africell Money.");
        } catch (RuntimeException e) {
            transactionTemplate.executeWithoutResult(status -> transactionRepository.deleteById(transactionId));
            throw e;
        }
        if (session == null || session.id() == null || session.id().isBlank() || session.redirectUrl() == null || session.redirectUrl().isBlank()) {
            transactionTemplate.executeWithoutResult(status -> transactionRepository.deleteById(transactionId));
            throw new IllegalStateException("Card payments are not available right now. Please pay with Orange Money or Africell Money.");
        }
        Transaction done = transactionTemplate.execute(status -> {
            Transaction t = transactionRepository.findById(transactionId)
                    .orElseThrow(() -> new IllegalStateException("Transaction disappeared during initiation"));
            t.setMonimePaymentCodeId(com.glr.deenwallet.monime.MonimeClient.CHECKOUT_PREFIX + session.id());
            return transactionRepository.save(t);
        });
        return new CardStart(done, session.redirectUrl());
    }

    /** Where a DeenWallet-balance payer's money came from: there is no phone number, so the transfer stores this marker. */
    public static final String DEEN_MARKER = "DEEN";

    /** Saves a partner deposit that a customer will pay from a DeenWallet balance (free; confirmed in the customer's app). */
    public Transaction initiateForBusinessWalletDeposit(BusinessDepositPayment p) {
        requireUsableUser(p.businessUserId());
        if (!userWallet.canSpend()) throw new IllegalStateException("This payment is not available right now.");
        final long minorUnits = p.amountMinor();
        if (minorUnits < 100) throw new IllegalArgumentException("Amount must be at least 1.00");
        if (p.dwOwnFeeMinor() < 0 || p.dwOwnFeeMinor() >= minorUnits || p.customerFeeMinor() < 0 || p.customerFeeMinor() > minorUnits) throw new IllegalStateException("This payment is not available right now.");
        final String transactionCode = generateTransactionCode();
        synchronized (userLock(p.businessUserId())) {
            return transactionTemplate.execute(status -> {
                if (transactionRepository.countLinkAwaitingSince(p.requestId(), Instant.now().minus(Duration.ofMinutes(15))) >= MAX_AWAITING_PER_LINK) {
                    throw new TooManyRequestsException("This payment is very busy right now. Please try again in a few minutes.");
                }
                return transactionRepository.save(Transaction.builder()
                        .userId(p.businessUserId())
                        .paymentRequestId(p.requestId())
                        .payerName(p.payerName())
                        .amountCurrency("SLE")
                        .amountValue(minorUnits)
                        .feeValue(p.customerFeeMinor())
                        .monimeDepositFeeValue(0L)
                        .deenWalletFeeValue(p.dwOwnFeeMinor())
                        .monimeWithdrawalFeeValue(0L)
                        .totalChargedValue(minorUnits + p.customerFeeMinor())
                        .sourceProviderId("deen")
                        .sourcePhone(DEEN_MARKER)
                        .serviceType(TransactionServiceType.BUSINESS_DEPOSIT)
                        .destinationHolderName(p.businessName())
                        .status(TransactionStatus.AWAITING_PAYMENT)
                        .smsSent(false)
                        .transactionCode(transactionCode)
                        .build());
            });
        }
    }

    /** Takes the money from the customer's balance for an open partner deposit. MUST run inside the caller's database transaction. */
    public void debitBusinessWalletPayment(UUID transactionId, UUID payerId, String note) {
        Transaction t = transactionRepository.findByIdForUpdate(transactionId).orElseThrow(() -> new IllegalArgumentException("This payment request was not found."));
        if (t.getStatus() != TransactionStatus.AWAITING_PAYMENT || t.getServiceType() != TransactionServiceType.BUSINESS_DEPOSIT) {
            throw new IllegalStateException("This payment request is no longer open. No money was taken.");
        }
        if (!userWallet.debitForTransaction(payerId, transactionId, t.getTotalChargedValue(), 0L, note)) {
            throw new IllegalArgumentException("Your DeenWallet balance is too low for this payment.");
        }
        t.setMonimePaymentCodeId(WALLET_PREFIX + transactionId);
        transactionRepository.save(t);
    }

    /** After the debit committed: tells the customer and credits the business wallet through the normal payment path. */
    public void finishBusinessWalletPayment(UUID transactionId, UUID payerId, String note) {
        Transaction t = transactionRepository.findById(transactionId).orElse(null);
        if (t == null) return;
        try {
            userWallet.notifySpend(payerId, t.getTotalChargedValue(), note);
        } catch (RuntimeException e) {
            log.warn("Could not notify about wallet payment {}: {}", t.getTransactionCode(), e.toString());
        }
        try {
            handlePaymentCodeProcessed(WALLET_PREFIX + transactionId);
        } catch (RuntimeException e) {
            // The money is already held and recorded; the scheduler completes the deposit.
            log.warn("Wallet-funded partner deposit {} will be completed by the scheduler: {}", t.getTransactionCode(), e.toString());
        }
    }

    /** A payment request was declined or timed out: nothing was taken, so just close it. */
    public void cancelBusinessWalletPayment(UUID transactionId) {
        transactionRepository.findByIdForUpdate(transactionId).ifPresent(t -> {
            if (t.getStatus() == TransactionStatus.AWAITING_PAYMENT) {
                t.setStatus(TransactionStatus.CANCELED);
                transactionRepository.save(t);
            }
        });
    }

    /**
     * A customer pays a partner deposit by card: the same amount and fee on top as mobile money; the provider's hosted card page takes the card
     * and the money lands in the wallet account. The business wallet is credited when the card payment is confirmed. Not @Transactional.
     */
    public CardStart initiateCardForBusinessDeposit(BusinessDepositPayment p, String returnUrl, String sessionName) {
        requireUsableUser(p.businessUserId());
        if (!userWallet.canSpend()) throw new IllegalStateException("This payment is not available right now.");
        final long minorUnits = p.amountMinor();
        if (minorUnits < 100) throw new IllegalArgumentException("Amount must be at least 1.00");
        final long customerFee = p.customerFeeMinor();
        final long ownPart = p.dwOwnFeeMinor();
        if (customerFee < 0 || ownPart < 0 || customerFee > minorUnits) throw new IllegalStateException("This payment is not available right now.");
        final String transactionCode = generateTransactionCode();

        final Transaction saved;
        synchronized (userLock(p.businessUserId())) {
            saved = transactionTemplate.execute(status -> {
                if (transactionRepository.countLinkAwaitingSince(p.requestId(), Instant.now().minus(Duration.ofMinutes(15))) >= MAX_AWAITING_PER_LINK) {
                    throw new TooManyRequestsException("This payment is very busy right now. Please try again in a few minutes.");
                }
                return transactionRepository.save(Transaction.builder()
                        .userId(p.businessUserId())
                        .paymentRequestId(p.requestId())
                        .payerName(p.payerName())
                        .amountCurrency("SLE")
                        .amountValue(minorUnits)
                        .feeValue(customerFee)
                        .monimeDepositFeeValue(p.monimeFeeMinor())
                        .deenWalletFeeValue(ownPart)
                        .monimeWithdrawalFeeValue(0L)
                        .totalChargedValue(minorUnits + customerFee)
                        .sourceProviderId("card")
                        .sourcePhone(CARD_MARKER)
                        .serviceType(TransactionServiceType.BUSINESS_DEPOSIT)
                        .destinationHolderName(p.businessName())
                        .status(TransactionStatus.AWAITING_PAYMENT)
                        .smsSent(false)
                        .transactionCode(transactionCode)
                        .build());
            });
        }
        final UUID transactionId = saved.getId();
        final com.glr.deenwallet.monime.CheckoutSessionResult session;
        try {
            session = monimeClient.createCheckoutSession(com.glr.deenwallet.monime.CreateCheckoutSessionRequest.cardOnly(
                    sessionName, returnUrl + "?paid=" + transactionId, returnUrl + "?cancel=1", transactionId.toString(),
                    minorUnits, customerFee).toAccount(userWallet.walletAccountId()), "checkout-" + transactionId);
        } catch (org.springframework.web.client.RestClientResponseException | org.springframework.web.client.ResourceAccessException e) {
            log.warn("Card checkout could not be created for partner deposit {}: {}", transactionCode, e.getMessage());
            transactionTemplate.executeWithoutResult(status -> transactionRepository.deleteById(transactionId));
            throw new IllegalStateException("Card payments are not available right now. Please pay with Orange Money or Africell Money.");
        } catch (RuntimeException e) {
            transactionTemplate.executeWithoutResult(status -> transactionRepository.deleteById(transactionId));
            throw e;
        }
        if (session == null || session.id() == null || session.id().isBlank() || session.redirectUrl() == null || session.redirectUrl().isBlank()) {
            transactionTemplate.executeWithoutResult(status -> transactionRepository.deleteById(transactionId));
            throw new IllegalStateException("Card payments are not available right now. Please pay with Orange Money or Africell Money.");
        }
        Transaction done = transactionTemplate.execute(status -> {
            Transaction t = transactionRepository.findById(transactionId)
                    .orElseThrow(() -> new IllegalStateException("Transaction disappeared during initiation"));
            t.setMonimePaymentCodeId(com.glr.deenwallet.monime.MonimeClient.CHECKOUT_PREFIX + session.id());
            return transactionRepository.save(t);
        });
        return new CardStart(done, session.redirectUrl());
    }

    /** The payer's page asks about one payment; while it is being sent out, also check with the provider in the background. */
    public void nudgeLinkPayment(UUID transactionId) {
        Transaction t = transactionRepository.findById(transactionId).orElse(null);
        if (t == null || t.getPaymentRequestId() == null) return;
        if (t.getStatus() == TransactionStatus.PAYING_OUT && t.getMonimePayoutId() != null) {
            nudgePayoutCheck(t.getMonimePayoutId());
        }
        nudgeCheckoutPayment(t);
    }

    /** Hosted-checkout payments (card on a payment link, Withdraw from Bank): ask the provider whether the payment went through. */
    private void nudgeCheckoutPayment(Transaction t) {
        final UUID transactionId = t.getId();
        // A hosted checkout payment has no payment webhook we can rely on yet: while the page is open, ask the provider
        // (at most every 4 seconds per payment) and carry on as soon as it says the card was charged.
        String cardRef = t.getMonimePaymentCodeId();
        if (t.getStatus() == TransactionStatus.AWAITING_PAYMENT && cardRef != null
                && cardRef.startsWith(com.glr.deenwallet.monime.MonimeClient.CHECKOUT_PREFIX)) {
            long nowMs = System.currentTimeMillis();
            if (CARD_NUDGED.size() > 2000) CARD_NUDGED.clear();
            Long last = CARD_NUDGED.get(transactionId);
            if (last != null && nowMs - last < 4000) return;
            CARD_NUDGED.put(transactionId, nowMs);
            PAYOUT_NUDGE_POOL.execute(() -> {
                try {
                    PaymentCodeResult c = monimeClient.getPaymentCode(cardRef);
                    String st = c == null || c.status() == null ? "" : c.status().toLowerCase();
                    if (st.equals("completed") || st.equals("processed")) {
                        handlePaymentCodeProcessed(cardRef);
                    } else if (st.equals("cancelled") || st.equals("canceled") || st.equals("expired")) {
                        cancelIfStillAwaiting(transactionId, BANK_MARKER.equals(t.getSourcePhone()) ? "The bank payment was cancelled or not completed. No money was taken." : "The card payment was cancelled or not completed. No money was taken.");
                    }
                } catch (RuntimeException e) {
                    log.debug("Card payment check for {} will be retried: {}", transactionId, e.toString());
                }
            });
        }
    }

    private void notifyLinkReceived(Transaction t) {
        String from = t.getPayerName() != null && !t.getPayerName().isBlank() ? t.getPayerName() : (CARD_MARKER.equals(t.getSourcePhone()) ? "a card payer" : isPayerUnknown(t.getSourcePhone()) ? "a payer" : mask(t.getSourcePhone()));
        String msg = "You received SLE " + display(t.getAmountValue()) + " from " + from
                + " through your payment link. It has been "
                + (t.getServiceType() == TransactionServiceType.WALLET_RECEIVE ? "added to your DeenWallet balance."
                : "sent to your " + (t.getServiceType() == TransactionServiceType.BANK_TRANSFER ? "bank account." : "mobile money account."));
        final String noticeTitle = t.getServiceType() == TransactionServiceType.WALLET_RECEIVE ? "CREDIT - Payment received" : "Payment received";   // money into the balance
        notificationService.create(t.getUserId(), "PAYMENT_LINK_RECEIVED", noticeTitle, msg, t.getId(), t.getTransactionCode());
        pushNotificationService.sendToUser(t.getUserId(), noticeTitle, msg,
                Map.of("type", "PAYMENT_LINK_RECEIVED", "transactionId", t.getId().toString()));
        try {
            final String payer = from;
            final String where = t.getServiceType() == TransactionServiceType.WALLET_RECEIVE ? "DeenWallet balance"
                    : t.getServiceType() == TransactionServiceType.BANK_TRANSFER ? "bank account" : "mobile money account";
            userRepository.findById(t.getUserId()).ifPresent(u ->
                    emailService.sendPaymentLinkReceivedEmail(u.getEmail(), t.getTransactionCode(), display(t.getAmountValue()), payer, where));
        } catch (RuntimeException e) {
            log.warn("Could not queue the payment link email for {}: {}", t.getTransactionCode(), e.getMessage());
        }
    }

    private static final java.util.concurrent.ConcurrentHashMap<UUID, Long> CARD_NUDGED = new java.util.concurrent.ConcurrentHashMap<>();

    private static final java.util.concurrent.ConcurrentHashMap<String, Boolean> LINK_LIMIT_NOTIFIED = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Tells the link owner, once a day, that a payment to their link was stopped by their daily limit. Runs in the
     * background so it is saved even though the caller's database transaction is rolled back.
     */
    private void notifyLinkLimitOwner(UUID ownerId, String detail) {
        try {
            if (LINK_LIMIT_NOTIFIED.size() > 5000) LINK_LIMIT_NOTIFIED.clear();
            if (LINK_LIMIT_NOTIFIED.putIfAbsent(ownerId + ":" + java.time.LocalDate.now(), Boolean.TRUE) != null) return;
            final String msg = "A payment to your payment link was stopped because it is above your daily limit. " + (detail == null ? "" : detail);
            PAYOUT_NUDGE_POOL.execute(() -> {
                try {
                    notificationService.create(ownerId, "PAYMENT_LINK_LIMIT", "Payment link limit reached", msg, null, null);
                    pushNotificationService.sendToUser(ownerId, "Payment link limit reached", msg, Map.of("type", "PAYMENT_LINK_LIMIT"));
                } catch (RuntimeException e) {
                    log.warn("Could not tell {} about the payment link limit: {}", ownerId, e.toString());
                }
            });
        } catch (RuntimeException e) {
            log.warn("Could not queue the payment link limit notice: {}", e.toString());
        }
    }

    private void notifyLinkDelayed(Transaction t) {
        String msg = "A payment of SLE " + display(t.getAmountValue()) + " through your payment link was received, but we could not "
                + "send it to your account yet. The money is safe and we are working on it. Reference " + t.getTransactionCode() + ".";
        notificationService.create(t.getUserId(), "PAYMENT_LINK_DELAYED", "Payment on its way", msg, t.getId(), t.getTransactionCode());
        pushNotificationService.sendToUser(t.getUserId(), "Payment on its way", msg,
                Map.of("type", "PAYMENT_LINK_DELAYED", "transactionId", t.getId().toString()));
    }

    private long toMinorUnits(BigDecimal amount) {
        if (amount == null || amount.compareTo(BigDecimal.ONE) < 0 || amount.scale() > 2) throw new IllegalArgumentException("Amount must be at least 1.00 and have at most 2 decimal places");
        try { return amount.movePointRight(2).longValueExact(); } catch (ArithmeticException e) { throw new IllegalArgumentException("Amount must have at most 2 decimal places"); }
    }

    /**
     * NEVER cancels on the clock alone. A payer may complete the USSD prompt at minute 9:59 while
     * the webhook is delayed or lost; cancelling then would keep their money with no payout.
     * Before cancelling, Monime's payment code is asked what really happened. If it was paid, the
     * payout is resumed. If Monime cannot be reached, nothing is cancelled and we retry next run.
     * Not @Transactional on purpose: Monime calls must not hold a DB connection.
     */
    public void expireStalePendingTransactions() {
        Instant now = Instant.now();
        Instant cutoff = now.minus(PAYMENT_CODE_TTL).minus(EXPIRY_GRACE);
        for (Transaction t : transactionRepository.findByStatusAndCreatedAtBefore(
                TransactionStatus.AWAITING_PAYMENT, cutoff, PageRequest.of(0, 50))) {
            try {
                reconcileAwaitingPayment(t.getId(), t.getMonimePaymentCodeId(), t.getCreatedAt());
            } catch (Exception e) {
                log.warn("Could not reconcile AWAITING_PAYMENT transaction {}: {}", t.getTransactionCode(), e.toString());
            }
        }
        closeStaleCheckouts(now);
        resumeInterruptedPayouts(now);
        if (safety.isFrozen()) return;   // frozen: money already collected waits until a super admin resumes
        // Money collected but the payout step was interrupted (e.g. Monime outage): resume it.
        for (Transaction t : transactionRepository.findByStatusAndCreatedAtBefore(
                TransactionStatus.PAID_IN, now.minusSeconds(120), PageRequest.of(0, 50))) {
            if (t.getMonimePayoutId() == null && t.getMonimePaymentCodeId() != null) {
                final String codeId = t.getMonimePaymentCodeId();
                try {
                    handlePaymentCodeProcessed(codeId);
                } catch (Exception e) {
                    log.warn("Could not resume payout for PAID_IN transaction {}: {}", t.getTransactionCode(), e.toString());
                }
            }
        }
    }

    /**
     * Hosted checkout pages (bank / card) are only valid for CHECKOUT_TTL. After that the page is closed at Monime
     * first, and the transaction is cancelled only when Monime confirms it closed. If the payer has already started
     * paying, Monime refuses to close it and the transaction is left for Monime's own result - money is never cancelled
     * on the clock alone.
     */
    private void closeStaleCheckouts(Instant now) {
        final String prefix = com.glr.deenwallet.monime.MonimeClient.CHECKOUT_PREFIX;
        for (Transaction t : transactionRepository.findByStatusAndCreatedAtBefore(
                TransactionStatus.AWAITING_PAYMENT, now.minus(CHECKOUT_TTL), PageRequest.of(0, 50))) {
            String ref = t.getMonimePaymentCodeId();
            if (ref == null || !ref.startsWith(prefix)) continue;
            try {
                String sessionId = ref.substring(prefix.length());
                com.glr.deenwallet.monime.CheckoutSessionResult s = monimeClient.getCheckoutSession(sessionId);
                String st = s == null || s.status() == null ? "" : s.status().toLowerCase();
                if (st.equals("completed") || st.equals("processed")) {
                    handlePaymentCodeProcessed(ref);
                } else if (st.equals("cancelled") || st.equals("canceled") || st.equals("expired")) {
                    cancelIfStillAwaiting(t.getId(), "The payment was not completed within 10 minutes. No money was taken.");
                } else if (monimeClient.deleteCheckoutSession(sessionId)) {
                    cancelIfStillAwaiting(t.getId(), "The payment was not completed within 10 minutes. No money was taken.");
                }
            } catch (Exception e) {
                log.warn("Could not close stale checkout for {}: {}", t.getTransactionCode(), e.toString());
            }
        }
    }

    /** An admin resend that was interrupted (timeout / crash) leaves PAYING_OUT with no payout id. Same key => safe retry. */
    private void resumeInterruptedPayouts(Instant now) {
        if (safety.isFrozen()) return;
        for (Transaction t : transactionRepository.findByStatusAndCreatedAtBefore(
                TransactionStatus.PAYING_OUT, now.minusSeconds(120), PageRequest.of(0, 50))) {
            if (t.getMonimePayoutId() != null) continue;
            final UUID id = t.getId();
            try {
                transactionTemplate.executeWithoutResult(st -> {
                    Transaction locked = transactionRepository.findByIdForUpdate(id).orElse(null);
                    if (locked == null || locked.getStatus() != TransactionStatus.PAYING_OUT
                            || locked.getMonimePayoutId() != null) return;
                    CreatePayoutRequest req = buildPayoutRequest(locked);
                    if (req == null) { moveToPayoutFailed(locked, "Destination account details are missing."); return; }
                    submitPayout(locked, req);
                });
            } catch (Exception e) {
                log.warn("Could not resume interrupted payout for {}: {}", t.getTransactionCode(), e.toString());
            }
        }
    }

    private void reconcileAwaitingPayment(UUID transactionId, String paymentCodeId, Instant createdAt) {
        if (paymentCodeId == null || paymentCodeId.isBlank()) {
            if (userWallet.spendExists(transactionId)) {
                // The balance WAS charged (the answer was lost): mark it paid and carry on, never cancel it.
                final String wb = WALLET_PREFIX + transactionId;
                transactionTemplate.executeWithoutResult(st -> transactionRepository.findByIdForUpdate(transactionId).ifPresent(t -> {
                    if (t.getMonimePaymentCodeId() == null) { t.setMonimePaymentCodeId(wb); transactionRepository.save(t); }
                }));
                handlePaymentCodeProcessed(wb);
                return;
            }
            cancelIfStillAwaiting(transactionId, "The payment code could not be created. No money was taken.");
            return;
        }
        if (paymentCodeId.startsWith(WALLET_PREFIX)) {
            handlePaymentCodeProcessed(paymentCodeId);   // paid from the balance: the payout was interrupted, resume it
            return;
        }
        PaymentCodeResult code;
        try {
            code = monimeClient.getPaymentCode(paymentCodeId);
        } catch (org.springframework.web.client.RestClientResponseException
                 | org.springframework.web.client.ResourceAccessException e) {
            log.warn("Monime unreachable while checking payment code {}; will retry", paymentCodeId);
            return; // unknown => never cancel
        }
        String status = code == null || code.status() == null ? "" : code.status().toLowerCase();
        if (status.equals("processed") || status.equals("completed")) {
            log.warn("Recovered missed payment_code.processed webhook for payment code {}", paymentCodeId);
            handlePaymentCodeProcessed(paymentCodeId);
        } else if (status.equals("expired") || status.equals("cancelled") || status.equals("canceled") || status.equals("failed")) {
            cancelIfStillAwaiting(transactionId, "Payment was not received before the payment window expired.");
        } else if (createdAt != null && !paymentCodeId.startsWith(com.glr.deenwallet.monime.MonimeClient.CHECKOUT_PREFIX)   // a card session is only closed by the provider saying so
                && createdAt.isBefore(Instant.now().minus(Duration.ofMinutes(60)))) {
            // Still not paid an hour after a 10-minute code was issued: it can no longer be paid.
            cancelIfStillAwaiting(transactionId, "Payment was not received before the payment window expired.");
        }
    }

    private void cancelIfStillAwaiting(UUID transactionId, String reason) {
        transactionTemplate.executeWithoutResult(st -> {
            Transaction t = transactionRepository.findByIdForUpdate(transactionId).orElse(null);
            if (t == null || t.getStatus() != TransactionStatus.AWAITING_PAYMENT) return; // re-check under lock
            t.setStatus(TransactionStatus.CANCELED);
            t.setFailureReason(reason);
            transactionRepository.save(t);
            if (t.getServiceType() == TransactionServiceType.WAEC_RESULT_PIN) {
                waecPinService.releaseForTransaction(t.getId());
            }
            if (t.getPaymentRequestId() != null) {   // a payer who never paid on a payment link: nothing to tell the owner
                log.info("Canceled unpaid payment-link transaction {}", t.getTransactionCode());
                return;
            }
            notificationService.create(t.getUserId(), "TRANSACTION_CANCELED", "Transfer canceled",
                    reason, t.getId(), t.getTransactionCode());
            pushNotificationService.sendToUser(t.getUserId(), "Transfer canceled", reason,
                    Map.of("type", "TRANSACTION_CANCELED", "transactionId", t.getId().toString()));

            log.info("Canceled unpaid transaction {}", t.getTransactionCode());
        });
    }

    /**
     * Monime also announces a paid payment code as payment_code.completed. Same handling as processed, but an id that
     * matches no transfer is only logged (it may not be a payment code id), so it cannot raise a false alarm.
     */
    public void handlePaymentCodeCompleted(String resourceId) {
        if (transactionRepository.findByMonimePaymentCodeId(resourceId).isEmpty()) {
            log.info("payment_code.completed for {} does not match a transfer; ignored", resourceId);
            return;
        }
        handlePaymentCodeProcessed(resourceId);
    }

    /**
     * Money is in: record it, then send the payout to the recipient.
     * Deliberately NOT @Transactional. The Monime payout call is slow network I/O (up to the 15 s
     * read timeout), so it must not hold a database connection or a row lock. Three short steps:
     *   1) transaction: lock the row, mark PAID_IN, decide what to pay out, COMMIT
     *   2) no transaction, no DB connection: call Monime (idempotent key payout-{transactionId})
     *   3) transaction: lock the row again and record what Monime answered
     * If the app dies between 1 and 3 the row stays PAID_IN with no payout id, and the expiry
     * scheduler resumes it after 120 s. Ambiguous Monime errors are rethrown so the webhook is retried.
     */
    public void handlePaymentCodeProcessed(String paymentCodeId) {
        if (!confirmPaymentWithProvider(paymentCodeId)) return;
        PayoutJob job = transactionTemplate.execute(st -> preparePayout(paymentCodeId));
        if (job == null) return;

        PayoutOutcome outcome = callMonimePayout(job);

        transactionTemplate.executeWithoutResult(st -> recordPayoutOutcome(paymentCodeId, outcome));
    }

    /**
     * Defence in depth: a webhook, even a correctly signed one, is not enough to send money out. The payment
     * code is read back from the payment provider and the payout only goes ahead when the provider itself says
     * it was paid, for exactly the amount we asked to collect. Returns false = do nothing now (an alert was raised).
     * Throws when the provider cannot answer yet, so the webhook is retried and the scheduler keeps trying.
     * Not @Transactional on purpose: it calls the provider.
     */
    private boolean confirmPaymentWithProvider(String paymentCodeId) {
        Transaction t = transactionRepository.findByMonimePaymentCodeId(paymentCodeId).orElse(null);
        if (t == null) {
            safety.alertOnce("unmatched:" + paymentCodeId, "UNMATCHED_PAYMENT", "Payment with no matching transfer",
                    "The payment provider reports a payment for payment code " + paymentCodeId
                            + " but there is no transfer for it here. Check the Monime dashboard.");
            return false;
        }
        TransactionStatus s = t.getStatus();
        boolean actionable = s == TransactionStatus.AWAITING_PAYMENT || s == TransactionStatus.PAID_IN
                || s == TransactionStatus.CANCELED
                || (s == TransactionStatus.FAILED && t.getPaidInAt() == null && t.getMonimePayoutId() == null);
        if (!actionable) return true;                                   // a repeat of something already handled
        if (s == TransactionStatus.PAID_IN && t.getMonimePayoutId() != null) return true;
        if (s == TransactionStatus.PAID_IN && safety.isFrozen()) return false;   // money is in; waiting for the freeze to end
        if (paymentCodeId.startsWith(WALLET_PREFIX)) {
            // Paid from the DeenWallet balance: the proof of payment is our own ledger entry, for exactly the amount due.
            if (userWallet.spendMatches(t.getId(), t.getTotalChargedValue())) return true;
            safety.alertOnce("walletspend:" + t.getId(), "WALLET_SPEND_MISSING", "Wallet payment not found",
                    "Transfer " + t.getTransactionCode() + " is marked as paid from a DeenWallet balance, but the wallet record does not match. Nothing was sent. Check it before doing anything.");
            return false;
        }
        if (!safety.verifyCashInEnabled()) return true;

        PaymentCodeResult code = monimeClient.getPaymentCode(paymentCodeId);   // a failure here is retried
        String st = code == null || code.status() == null ? "" : code.status().toLowerCase();
        if (st.equals("failed") || st.equals("expired") || st.equals("cancelled") || st.equals("canceled")) {
            safety.alertOnce("notconfirmed:" + t.getId(), "PAYMENT_NOT_CONFIRMED", "Payment not confirmed",
                    "Transfer " + t.getTransactionCode() + " was reported as paid, but the payment provider says the payment code is "
                            + st + ". Nothing was sent. Check the Monime dashboard.");
            return false;
        }
        log.info("Cash-in check for {}: provider status={}, provider amount={}, expected {}",
                t.getTransactionCode(), st.isEmpty() ? "unknown" : st,
                code == null || code.amount() == null ? "none" : code.amount().value() + " " + code.amount().currency(),
                t.getTotalChargedValue());
        if (!st.equals("processed") && !st.equals("completed")) {
            throw new IllegalStateException("The payment provider does not yet confirm payment for transfer "
                    + t.getTransactionCode() + " (status: " + (st.isEmpty() ? "unknown" : st) + "); will retry.");
        }
        Money paid = code.amount();
        boolean wrongAmount = paid != null && paid.value() != t.getTotalChargedValue();
        boolean wrongCurrency = paid != null && paid.currency() != null && t.getAmountCurrency() != null
                && !paid.currency().equalsIgnoreCase(t.getAmountCurrency());
        if (wrongAmount || wrongCurrency) {
            String shown = paid.value() + " " + paid.currency();
            if (safety.blockOnAmountMismatch()) {
                safety.alertOnce("amount:" + t.getId(), "PAYMENT_AMOUNT_MISMATCH", "Payment amount does not match",
                        "Transfer " + t.getTransactionCode() + ": the payment provider shows " + shown + " but we asked for "
                                + t.getTotalChargedValue() + ". Nothing was sent. Check the Monime dashboard.");
                return false;
            }
            // The provider confirmed the payment; the payout amount comes from our own record. Note it for the admins.
            safety.alertOnce("amount:" + t.getId(), "PAYMENT_AMOUNT_NOTE", "Payment amount differs",
                    "Transfer " + t.getTransactionCode() + ": the payment provider shows " + shown + " but we asked for "
                            + t.getTotalChargedValue() + ". The payment is confirmed and the payout was sent. Please check it in Monime.");
        }
        return true;
    }

    /** A payout must never be larger than what was collected from the customer. */
    private static boolean payoutAmountsConsistent(Transaction t) {
        Long amount = t.getAmountValue();
        Long total = t.getTotalChargedValue();
        Long fee = t.getFeeValue();
        return amount != null && total != null && amount > 0 && amount + (fee == null ? 0L : fee) <= total;
    }

    /** What step 2 needs. Plain data: no entity, so nothing depends on an open transaction. */
    private record PayoutJob(CreatePayoutRequest request, String key, String transactionCode) {}

    /** What Monime answered: either an accepted payout, or a definite rejection reason. */
    private record PayoutOutcome(PayoutResult payout, String rejectedReason) {}

    /** Step 1. Runs inside a short transaction. Returns null when there is nothing to pay out. */
    private PayoutJob preparePayout(String paymentCodeId) {
        Optional<Transaction> maybeTransaction =
                transactionRepository.findByMonimePaymentCodeIdForUpdate(paymentCodeId);

        if (maybeTransaction.isEmpty()) {
            log.warn("Received payment_code.processed for unknown payment code {}", paymentCodeId);
            return null;
        }

        Transaction transaction = maybeTransaction.get();

        TransactionStatus current = transaction.getStatus();
        // A payer can legitimately pay AFTER we cancelled/failed the row (late USSD, delayed webhook).
        // Their money is in; it must be paid out, never ignored.
        boolean latePayment = current == TransactionStatus.CANCELED
                || (current == TransactionStatus.FAILED
                && transaction.getPaidInAt() == null
                && transaction.getMonimePayoutId() == null);
        boolean resumable = current == TransactionStatus.AWAITING_PAYMENT
                || current == TransactionStatus.PAID_IN
                || latePayment;
        if (!resumable) {
            log.info("Ignoring duplicate payment_code.processed for transaction {} (already in status {})",
                    transaction.getId(), current);
            return null;
        }
        if (current == TransactionStatus.PAID_IN && transaction.getMonimePayoutId() != null) {
            return null;
        }
        if (latePayment) {
            log.warn("Late payment received for {} transaction {}: recovering and paying out",
                    current, transaction.getTransactionCode());
            transaction.setFailureReason(null);
        }
        if (transaction.getPaidInAt() == null) {
            transaction.setPaidInAt(Instant.now());
        }
        if (current != TransactionStatus.PAID_IN) {
            transaction.setStatus(TransactionStatus.PAID_IN);
            transactionRepository.saveAndFlush(transaction);
        }

        if (transaction.getServiceType() == TransactionServiceType.WAEC_RESULT_PIN) {
            completeWaecPurchase(transaction);
            return null;
        }
        if (safety.isFrozen()) {
            log.warn("Payout for {} is on hold: money movement is frozen", transaction.getTransactionCode());
            return null;   // stays PAID_IN; the scheduler resumes it after a super admin resumes
        }
        if (transaction.getServiceType() == TransactionServiceType.BUSINESS_DEPOSIT) {
            completeBusinessDeposit(transaction);
            return null;
        }
        if (transaction.getServiceType() == TransactionServiceType.WALLET_RECEIVE) {
            completeWalletReceive(transaction);
            return null;
        }
        if (!payoutAmountsConsistent(transaction)) {
            safety.alertOnce("guard:" + transaction.getId(), "PAYOUT_GUARD", "Payout blocked by a safety check",
                    "Transfer " + transaction.getTransactionCode() + " has amounts that do not add up. Nothing was sent. Check it before doing anything.");
            moveToPayoutFailed(transaction, "This transfer failed an internal safety check and was not sent. Support is looking at it.");
            return null;
        }

        // The payout is idempotent (key payout-{transactionId}), so resuming is always safe.
        CreatePayoutRequest payoutRequest;
        if (transaction.getServiceType() == TransactionServiceType.BANK_TRANSFER) {
            String accountNumber = transaction.getDestinationBankAccountNumber();
            if (accountNumber == null || accountNumber.isBlank()) {
                moveToPayoutFailed(transaction, "The bank account details were missing when the funding payment was received.");
                return null;
            }
            payoutRequest = CreatePayoutRequest.toBank(
                    new Money(transaction.getAmountCurrency(), transaction.getAmountValue()),
                    transaction.getDestinationBankProviderId(), accountNumber,
                    payoutSourceAccount(transaction));
        } else {
            payoutRequest = CreatePayoutRequest.toMobileMoney(
                    new Money(transaction.getAmountCurrency(), transaction.getAmountValue()),
                    transaction.getDestinationProviderId(), transaction.getDestinationPhone(),
                    payoutSourceAccount(transaction));
        }
        return new PayoutJob(payoutRequest, payoutKey(transaction), transaction.getTransactionCode());
    }

    /** Step 2. NO transaction. Same error rules as submitPayout: ambiguous outcomes are rethrown. */
    private PayoutOutcome callMonimePayout(PayoutJob job) {
        if (safety.isFrozen()) {
            throw new IllegalStateException("Money movement is paused; the payout will be sent after it resumes.");
        }
        try {
            PayoutResult payout = monimeClient.createPayout(job.request(), job.key());
            if (payout == null || payout.id() == null || payout.id().isBlank()) {
                // Ambiguous: the payout may exist. Retry with the same idempotency key.
                throw new IllegalStateException("Payment provider returned no payout id; will retry.");
            }
            return new PayoutOutcome(payout, null);
        } catch (org.springframework.web.client.ResourceAccessException e) {
            log.error("Payout request timed out for transaction {}", job.transactionCode(), e);
            throw e;
        } catch (org.springframework.web.client.RestClientResponseException e) {
            int status = e.getStatusCode().value();
            if (status == 429 || status == 408 || status == 409 || status >= 500) {
                log.error("Transient Monime payout failure for transaction {}: status={}",
                        job.transactionCode(), status, e);
                throw e;
            }
            log.error("Monime rejected payout for transaction {}: status={} body={}",
                    job.transactionCode(), status, e.getResponseBodyAsString());
            return new PayoutOutcome(null, "The recipient payout was rejected by the payment provider.");
        }
    }

    /** Step 3. Short transaction: write down what Monime answered. */
    private void recordPayoutOutcome(String paymentCodeId, PayoutOutcome outcome) {
        Transaction transaction = transactionRepository.findByMonimePaymentCodeIdForUpdate(paymentCodeId).orElse(null);
        if (transaction == null) return;
        if (transaction.getStatus() != TransactionStatus.PAID_IN || transaction.getMonimePayoutId() != null) {
            // A retry or the scheduler already recorded this (idempotent) payout.
            log.info("Payout for transaction {} already recorded (status {}); nothing to do",
                    transaction.getTransactionCode(), transaction.getStatus());
            return;
        }
        if (outcome.rejectedReason() != null) {
            moveToPayoutFailed(transaction, outcome.rejectedReason());
            return;
        }
        PayoutResult payout = outcome.payout();
        transaction.setMonimePayoutId(payout.id());
        if ("failed".equalsIgnoreCase(payout.status())) {
            String reason = payout.failureDetail() != null && payout.failureDetail().message() != null
                    ? payout.failureDetail().message()
                    : "The recipient payout was rejected or could not be completed by the payment provider.";
            moveToPayoutFailed(transaction, reason);
            return;
        }
        transaction.setStatus(TransactionStatus.PAYING_OUT);
        transactionRepository.save(transaction);
    }

    /**
     * Shared by mobile-money and bank payouts. Ambiguous outcomes (timeouts, 5xx, 429, empty body)
     * are rethrown so the webhook stays retryable: the idempotency key makes the retry safe, and
     * we must NOT refund while the payout might still have been accepted (that would pay twice).
     * Only a definite rejection moves the money to the refund path.
     */
    private void submitPayout(Transaction transaction, CreatePayoutRequest payoutRequest) {
        PayoutResult payout;
        try {
            payout = monimeClient.createPayout(payoutRequest, payoutKey(transaction));
        } catch (org.springframework.web.client.ResourceAccessException e) {
            log.error("Payout request timed out for transaction {}", transaction.getTransactionCode(), e);
            throw e;
        } catch (org.springframework.web.client.RestClientResponseException e) {
            int status = e.getStatusCode().value();
            if (status == 429 || status == 408 || status == 409 || status >= 500) {
                log.error("Transient Monime payout failure for transaction {}: status={}",
                        transaction.getTransactionCode(), status, e);
                throw e;
            }
            log.error("Monime rejected payout for transaction {}: status={} body={}",
                    transaction.getTransactionCode(), status, e.getResponseBodyAsString());
            moveToPayoutFailed(transaction, "The recipient payout was rejected by the payment provider.");
            return;
        }

        if (payout == null || payout.id() == null || payout.id().isBlank()) {
            // Ambiguous: the payout may exist. Retry with the same idempotency key.
            throw new IllegalStateException("Payment provider returned no payout id; will retry.");
        }

        transaction.setMonimePayoutId(payout.id());
        if ("failed".equalsIgnoreCase(payout.status())) {
            String reason = payout.failureDetail() != null && payout.failureDetail().message() != null
                    ? payout.failureDetail().message()
                    : "The recipient payout was rejected or could not be completed by the payment provider.";
            moveToPayoutFailed(transaction, reason);
            return;
        }
        transaction.setStatus(TransactionStatus.PAYING_OUT);
        transactionRepository.save(transaction);
    }

    /**
     * Money is in but cannot be delivered. A transfer paid from the customer's DeenWallet balance is refunded to that balance
     * automatically (see autoRefundWalletPayout). Every other kind waits in PAYOUT_FAILED for an
     * admin (Failed Payouts section) to resend or refund it. The failure is recorded, the customer is
     * told why by in-app notification and email (first failure only, not on every admin resend), and an
     * ALERT line is logged. Runs inside the caller's transaction.
     */
    private void moveToPayoutFailed(Transaction transaction, String reason) {
        String clean = normalizeFailureReason(reason, "The transfer could not be completed.");
        boolean firstFailure = transaction.getPayoutAttempt() == 0;
        transaction.setStatus(TransactionStatus.PAYOUT_FAILED);
        transaction.setFailureReason(clean);
        transaction.setPayoutFailedAt(Instant.now());
        final boolean auto = autoRefundable(transaction);
        transaction.setRefundDestination(auto && !isWalletFunded(transaction) ? REFUND_TO_WALLET : null);
        transactionRepository.save(transaction);
        recordAction(transaction.getId(), firstFailure ? "PAYOUT_FAILED" : "RESEND_FAILED", null, null, clean);
        if (auto) {
            log.warn("Payout failed for transaction {} ({}); the customer's DeenWallet balance is refunded automatically: {}",
                    transaction.getTransactionCode(), transaction.getId(), clean);
            scheduleAutoRefund(transaction.getId());
            return;
        }
        log.error("ALERT payout failed for transaction {} ({}), awaiting admin: {}",
                transaction.getTransactionCode(), transaction.getId(), clean);

        try {
            adminAlerts.notifyAdmins(null, "failed-payouts", "PAYOUT_FAILED", "Payout failed",
                    (firstFailure ? "A customer transfer could not be delivered: " : "A resend failed again: ")
                            + transaction.getTransactionCode() + ". Open Failed Payouts to resend or refund it.");
        } catch (RuntimeException e) {
            log.warn("Could not alert admins about failed payout {}: {}", transaction.getTransactionCode(), e.toString());
        }

        if (firstFailure && transaction.getPaymentRequestId() != null) {
            notifyLinkDelayed(transaction);
        } else if (firstFailure) {
            String msg = "We couldn't deliver transfer " + transaction.getTransactionCode()
                    + ". Your money is safe. Contact support with this number and we will retry or refund it.";
            notificationService.create(transaction.getUserId(), "TRANSACTION_PAYOUT_FAILED",
                    "Transfer delayed", msg, transaction.getId(), transaction.getTransactionCode());
            pushNotificationService.sendToUser(transaction.getUserId(), "Transfer delayed", msg,
                    Map.of("type", "TRANSACTION_PAYOUT_FAILED", "transactionId", transaction.getId().toString()));
            userRepository.findById(transaction.getUserId()).ifPresent(u ->
                    emailService.sendPayoutFailedEmail(u.getEmail(), transaction.getTransactionCode(),
                            display(transaction.getAmountValue()), display(transaction.getTotalChargedValue()),
                            recipientLabel(transaction), clean, transaction.getSourcePhone()));
        }
    }

    /**
     * A transfer whose payout failed goes back into the customer's DeenWallet balance by itself, with no admin step, when the customer
     * paid it from that balance, with mobile money (a normal instant transfer), or by bank or card on the provider's page (Withdraw from
     * Bank / Card). Never for WAEC pins or payment-link payments (the payer there is not the account holder), and never for a row whose
     * amounts do not add up (an admin checks that one).
     */
    private static boolean autoRefundable(Transaction t) {
        if (t.getPaymentRequestId() != null) return false;
        if (t.getServiceType() != TransactionServiceType.MOBILE_MONEY && t.getServiceType() != TransactionServiceType.BANK_TRANSFER) return false;
        if (!payoutAmountsConsistent(t)) return false;
        if (isWalletFunded(t)) return true;
        return collectedFromCustomer(t) && t.getRefundAttempt() < 3 && walletRefundAmount(t) > 0;
    }

    /**
     * True when the account owner's own money arrived in the main account: by mobile money, or on the provider's bank / card page
     * (Withdraw from Bank / Card). Not the balance (handled separately) and not a payment-link payer (CARD or DEEN marker), whose money is not the account holder's.
     */
    private static boolean collectedFromCustomer(Transaction t) {
        String s = t.getSourcePhone(), code = t.getMonimePaymentCodeId();
        if (s == null || s.isBlank() || code == null || code.isBlank()) return false;
        return !(WALLET_MARKER.equals(s) || CARD_MARKER.equals(s) || DEEN_MARKER.equals(s));
    }

    /**
     * What goes back into the DeenWallet balance when a payout failed: everything the customer paid, except the provider's collection fee
     * that was already taken when the money arrived (nothing is kept from a payment made from the balance). Returns 0 when the saved
     * amounts do not allow a safe answer (no fee saved, a fee larger than the payment, or less than the amount to be sent): such a row
     * is never refunded automatically.
     */
    public static long walletRefundAmount(Transaction t) {
        long total = t.getTotalChargedValue() == null ? 0L : t.getTotalChargedValue();
        if (total <= 0) return 0L;
        if (isWalletFunded(t)) return total;
        Long fee = t.getMonimeDepositFeeValue();
        if (fee == null || fee < 0 || fee > total) return 0L;
        long back = total - fee;
        long amount = t.getAmountValue() == null ? 0L : t.getAmountValue();
        return amount > 0 && back >= amount ? back : 0L;
    }

    /** Only a refund that was decided when the payout failed (or a balance-paid transfer) is done automatically. */
    private static boolean autoRefundFlagged(Transaction t) {
        return isWalletFunded(t) || REFUND_TO_WALLET.equals(t.getRefundDestination());
    }

    /** Starts the automatic refund right after the failure is saved (on its own thread, so the saved row is visible). The scheduler repeats it if this is missed. */
    private void scheduleAutoRefund(UUID id) {
        final Runnable run = () -> {
            try {
                autoRefundWalletPayout(id, false);
            } catch (RuntimeException e) {
                log.warn("Automatic refund of {} will be retried by the scheduler: {}", id, e.toString());
            }
        };
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            java.util.concurrent.CompletableFuture.runAsync(run);
                        }
                    });
        } else {
            java.util.concurrent.CompletableFuture.runAsync(run);
        }
    }

    /**
     * Moves one failed wallet-funded payout to REFUND_PENDING and pays it back into the DeenWallet balance (once: the refund is keyed by the transfer).
     * verifyWithProvider is true for rows found later by the scheduler: Monime is asked first, so a payout that actually went through is never refunded.
     * Throws IllegalStateException when that check could not be done; the scheduler tries again.
     */
    public void autoRefundWalletPayout(UUID id, boolean verifyWithProvider) {
        if (safety.isFrozen()) return;
        Transaction cur = transactionRepository.findById(id).orElse(null);
        if (cur == null || cur.getStatus() != TransactionStatus.PAYOUT_FAILED || !autoRefundable(cur) || !autoRefundFlagged(cur)) return;
        if (verifyWithProvider) assertPreviousPayoutFailed(cur);
        Boolean claimed = transactionTemplate.execute(st -> {
            Transaction t = transactionRepository.findByIdForUpdate(id).orElse(null);
            if (t == null || t.getStatus() != TransactionStatus.PAYOUT_FAILED || !autoRefundable(t) || !autoRefundFlagged(t)) return false;
            t.setStatus(TransactionStatus.REFUND_PENDING);
            transactionRepository.save(t);
            long fee = isWalletFunded(t) ? 0L : (t.getMonimeDepositFeeValue() == null ? 0L : t.getMonimeDepositFeeValue());
            recordAction(id, "REFUND", null, null, "Refund of SLE " + display(walletRefundAmount(t))
                    + " to the customer's DeenWallet balance (automatic: the payout failed"
                    + (fee > 0 ? "; only the provider's collection fee of SLE " + display(fee) + " is kept" : "") + ")");
            return true;
        });
        if (Boolean.TRUE.equals(claimed)) processRefund(id);
    }

    private void recordAction(UUID transactionId, String action, UUID actorId, String actorEmail, String detail) {
        recoveryActions.save(PayoutRecoveryAction.builder()
                .transactionId(transactionId).action(action).actorId(actorId).actorEmail(actorEmail)
                .detail(detail == null ? null : (detail.length() > 1000 ? detail.substring(0, 1000) : detail))
                .build());
    }

    /**
     * What a customer gets back when a transfer could not be delivered: the amount plus the unused payout fee.
     * Monime's collection fee (already taken when the money arrived) and DeenWallet's own fee stay with us, so only 2% of 3% is kept.
     * A payment made from the DeenWallet balance and a WAEC pin are refunded in full, and so is a record with no fee split.
     */
    public static long refundAmount(Transaction t) {
        long total = t.getTotalChargedValue() == null ? 0L : t.getTotalChargedValue();
        if (isWalletFunded(t) || t.getServiceType() == TransactionServiceType.WAEC_RESULT_PIN) return total;
        long kept = (t.getMonimeDepositFeeValue() == null ? 0L : t.getMonimeDepositFeeValue())
                + (t.getDeenWalletFeeValue() == null ? 0L : t.getDeenWalletFeeValue());
        long amount = t.getAmountValue() == null ? 0L : t.getAmountValue();
        long back = total - kept;
        return back < amount ? total : back;
    }

    private static String display(Long minorUnits) {
        return BigDecimal.valueOf(minorUnits == null ? 0 : minorUnits).movePointLeft(2).toPlainString();
    }

    private static String mask(String phone) {
        return phone == null || phone.length() < 4 ? phone : phone.substring(0, phone.length() - 4) + "****";
    }

    private static String recipientLabel(Transaction t) {
        if (t.getServiceType() == TransactionServiceType.WAEC_RESULT_PIN) {
            return "WAEC Result Pin";
        }
        if (t.getServiceType() == TransactionServiceType.BANK_TRANSFER) {
            return (t.getDestinationBankName() == null ? "the selected bank" : t.getDestinationBankName())
                    + " account " + mask(t.getDestinationBankAccountNumber());
        }
        return mask(t.getDestinationPhone());
    }

    /** First attempt keeps the original key; each admin resend uses a new one (the old key would replay the failed payout). */
    private static String payoutKey(Transaction t) {
        return t.getPayoutAttempt() == 0 ? "payout-" + t.getId() : "payout-" + t.getId() + "-" + t.getPayoutAttempt();
    }

    /**
     * A refund is paid from the account the customer's money went into: WAEC pin orders from the WAEC account
     * (unless they were created before it existed, see waecAccountSince), everything else from the main account.
     */
    private String refundSourceAccount(Transaction t) {
        String main = monimeProperties.defaultFinancialAccountId();
        String waec = monimeProperties.waecFinancialAccountId();
        if (t.getServiceType() == TransactionServiceType.WALLET_RECEIVE || t.getServiceType() == TransactionServiceType.BUSINESS_DEPOSIT) {   // the payer's money went into the wallet account
            String w = userWallet.walletAccountId();
            return w == null || w.isBlank() ? main : w.trim();
        }
        if (t.getServiceType() != TransactionServiceType.WAEC_RESULT_PIN || waec == null || waec.isBlank()) return main;
        String since = monimeProperties.waecAccountSince();
        if (since != null && !since.isBlank() && t.getCreatedAt() != null) {
            try {
                if (t.getCreatedAt().isBefore(java.time.Instant.parse(since.trim()))) return main;
            } catch (java.time.format.DateTimeParseException e) {
                log.warn("MONIME_WAEC_ACCOUNT_SINCE is not a valid time ({}); ignoring it", since);
            }
        }
        return waec.trim();
    }

    private CreatePayoutRequest buildPayoutRequest(Transaction t) {
        Money amount = new Money(t.getAmountCurrency(), t.getAmountValue());
        if (t.getServiceType() == TransactionServiceType.BANK_TRANSFER) {
            String acct = t.getDestinationBankAccountNumber();
            if (acct == null || acct.isBlank()) return null;
            return CreatePayoutRequest.toBank(amount, t.getDestinationBankProviderId(), acct,
                    payoutSourceAccount(t));
        }
        return CreatePayoutRequest.toMobileMoney(amount, t.getDestinationProviderId(), t.getDestinationPhone(),
                payoutSourceAccount(t));
    }

    @Transactional
    public void handlePayoutCompleted(String payoutId) {
        Optional<Transaction> maybeTransaction =
                transactionRepository.findByMonimePayoutIdForUpdate(payoutId);

        if (maybeTransaction.isEmpty()) {
            if (safety.payoutIsOurs(payoutId)) {
                log.info("payout.completed for {} belongs to a refund or an admin withdrawal; nothing to do here", payoutId);
                return;
            }
            log.warn("Received payout.completed for unknown payout {}", payoutId);
            safety.alertOnce("unknown-payout:" + payoutId, "UNKNOWN_PAYOUT", "Unknown payout completed",
                    "Monime says a payout was completed, but it is not one of our transfers, refunds or withdrawals. "
                            + "If you did not send it yourself, check the Monime dashboard. Reference: " + payoutId);
            return;
        }

        Transaction transaction = maybeTransaction.get();

        if (transaction.getStatus() != TransactionStatus.PAYING_OUT) {
            log.info("Ignoring duplicate payout.completed for transaction {} (already in status {})",
                    transaction.getId(), transaction.getStatus());
            return;
        }

        transaction.setStatus(TransactionStatus.COMPLETED);
        transactionRepository.save(transaction);
        if (isWalletFunded(transaction)) sweeps.accrue("wtfee-" + transaction.getId(), com.glr.deenwallet.userwallet.WalletSweepService.MAIN, ownFee(transaction), "Transfer fee");   // paid from the balance: 2% leaves the balance, Monime keeps 1% at the payout, only DeenWallet's 1% is ours

        BigDecimal displayAmount = BigDecimal.valueOf(transaction.getAmountValue()).movePointLeft(2);
        boolean bankTransfer = transaction.getServiceType() == TransactionServiceType.BANK_TRANSFER;

        if (transaction.getPaymentRequestId() != null) {
            notifyLinkReceived(transaction);
            return;
        }

        if (!bankTransfer && transaction.getDestinationPhone() != null) {
            String smsMessage = "You have received " + transaction.getAmountCurrency() + " "
                    + displayAmount + " via DeenWallet Transfer.";
            smsSender.send(transaction.getDestinationPhone(), smsMessage);
            transaction.setSmsSent(true);
            transactionRepository.save(transaction);
        }

        String completionMessage = CARD_IN_MARKER.equals(transaction.getSourcePhone())
                ? "Your card withdrawal of " + transaction.getAmountCurrency() + " " + displayAmount + " was sent to your mobile money account successfully."
                : BANK_MARKER.equals(transaction.getSourcePhone())
                ? "Your bank withdrawal of " + transaction.getAmountCurrency() + " " + displayAmount + " was sent to your mobile money account successfully."
                : bankTransfer
                ? "Your bank transfer of " + transaction.getAmountCurrency() + " " + displayAmount + " was completed successfully."
                : "Your transfer of " + transaction.getAmountCurrency() + " " + displayAmount + " was completed successfully.";

        notificationService.create(
                transaction.getUserId(),
                "TRANSACTION_COMPLETED",
                "Transfer complete",
                completionMessage,
                transaction.getId(),
                transaction.getTransactionCode()
        );

        pushNotificationService.sendToUser(
                transaction.getUserId(),
                "Transfer complete",
                completionMessage,
                Map.of("type", "TRANSACTION_COMPLETED", "transactionId", transaction.getId().toString())
        );

        userRepository.findById(transaction.getUserId())
                .ifPresent(user -> emailService.sendTransactionCompletedEmail(user.getEmail(), transaction));
    }

    @Transactional
    public void handlePaymentCodeFailed(String paymentCodeId, String reason) {
        Optional<Transaction> maybeTransaction = transactionRepository.findByMonimePaymentCodeIdForUpdate(paymentCodeId);
        if (maybeTransaction.isEmpty()) return;
        Transaction transaction = maybeTransaction.get();
        if (transaction.getStatus() != TransactionStatus.AWAITING_PAYMENT) return;

        String failureReason = normalizeFailureReason(
                reason,
                "The payment code could not be completed by the payment provider."
        );

        transaction.setStatus(TransactionStatus.FAILED);
        transaction.setFailureReason(failureReason);
        transactionRepository.save(transaction);
        if (transaction.getServiceType() == TransactionServiceType.WAEC_RESULT_PIN) {
            waecPinService.releaseForTransaction(transaction.getId());
        }

        if (transaction.getPaymentRequestId() != null) return;   // payment link: the payer's page shows this, the owner is not told
        notificationService.create(
                transaction.getUserId(),
                "TRANSACTION_FAILED",
                "Transfer failed",
                failureReason,
                transaction.getId(),
                transaction.getTransactionCode()
        );

        pushNotificationService.sendToUser(
                transaction.getUserId(),
                "Transfer failed",
                failureReason,
                Map.of(
                        "type", "TRANSACTION_FAILED",
                        "transactionId", transaction.getId().toString()
                )
        );
    }

    @Transactional
    public void handlePayoutFailed(String payoutId) {
        handlePayoutFailed(payoutId, null);
    }

    @Transactional
    public void handlePayoutFailed(String payoutId, String reason) {
        Optional<Transaction> maybeTransaction =
                transactionRepository.findByMonimePayoutIdForUpdate(payoutId);

        if (maybeTransaction.isEmpty()) {
            if (safety.payoutIsOurs(payoutId)) {
                log.info("payout.failed for {} belongs to a refund or an admin withdrawal; nothing to do here", payoutId);
                return;
            }
            log.warn("Received payout.failed for unknown payout {}", payoutId);
            safety.alertOnce("unknown-payout:" + payoutId, "UNKNOWN_PAYOUT", "Unknown payout failed",
                    "Monime says a payout failed, but it is not one of our transfers, refunds or withdrawals. "
                            + "If you did not send it yourself, check the Monime dashboard. Reference: " + payoutId);
            return;
        }

        Transaction transaction = maybeTransaction.get();

        if (transaction.getStatus() != TransactionStatus.PAYING_OUT
                && transaction.getStatus() != TransactionStatus.PAID_IN) {
            log.info("Ignoring duplicate payout.failed for transaction {} (already in status {})",
                    transaction.getId(), transaction.getStatus());
            return;
        }

        moveToPayoutFailed(transaction, reason);
    }

    /**
     * Sends one refund payout. Refunds are only started by an admin (requestRefund); RefundScheduler just finishes them.
     * The fixed idempotency key refund-{id} means a crash or timeout can never produce a second refund. A refund
     * the provider rejects goes to NEEDS_REVIEW for a person to handle.
     */
    public void processRefund(UUID transactionId) {
        if (safety.isFrozen()) return;   // refunds wait while money movement is frozen
        Transaction t = transactionRepository.findById(transactionId).orElse(null);
        if (t == null || t.getStatus() != TransactionStatus.REFUND_PENDING) return;

        if (isWalletFunded(t)) {   // paid from the balance: the refund goes back into the balance, once
            refundToWallet(t.getId());
            return;
        }
        if (REFUND_TO_WALLET.equals(t.getRefundDestination())) {   // paid by mobile money, payout failed: the refund goes into the DeenWallet balance
            refundMainToWallet(t);
            return;
        }

        if (t.getRefundPayoutId() != null) {
            resolveRefundPayout(t);
            return;
        }

        if (isPayerUnknown(t.getSourcePhone()) || PAYER_UNKNOWN_PROVIDER.equals(t.getSourceProviderId())) {
            rollbackRefund(t.getId(), "The number that paid is not known for this payment (the provider did not report it). Ask the customer for the exact number, type it in the Refund number box and refund again.");
            return;
        }

        CreatePayoutRequest request = CreatePayoutRequest.toMobileMoney(
                new Money(t.getAmountCurrency(), refundAmount(t)),
                t.getSourceProviderId(), t.getSourcePhone(),
                refundSourceAccount(t));
        PayoutResult payout;
        try {
            payout = monimeClient.createPayout(request, "refund-" + t.getId() + (t.getRefundAttempt() > 0 ? "-" + t.getRefundAttempt() : ""));
        } catch (org.springframework.web.client.ResourceAccessException e) {
            log.warn("Refund request timed out for {}; will retry", t.getTransactionCode());
            return;
        } catch (org.springframework.web.client.RestClientResponseException e) {
            int status = e.getStatusCode().value();
            if (status == 429 || status == 408 || status == 409 || status >= 500) {
                log.warn("Transient refund failure for {} (HTTP {}); will retry", t.getTransactionCode(), status);
                return;
            }
            rollbackRefund(t.getId(), "Refund rejected by the provider (HTTP " + status + "): " + e.getResponseBodyAsString());
            return;
        }
        if (payout == null || payout.id() == null || payout.id().isBlank()) {
            log.warn("Refund for {} returned no payout id; will retry with the same key", t.getTransactionCode());
            return;
        }
        final String refundPayoutId = payout.id();
        transactionTemplate.executeWithoutResult(st ->
                transactionRepository.findByIdForUpdate(transactionId).ifPresent(x -> {
                    if (x.getStatus() == TransactionStatus.REFUND_PENDING && x.getRefundPayoutId() == null) {
                        x.setRefundPayoutId(refundPayoutId);
                        transactionRepository.save(x);
                    }
                }));
        // The refund payout may already be terminal.
        transactionRepository.findById(transactionId).ifPresent(this::resolveRefundPayout);
    }

    private void refundToWallet(UUID transactionId) {
        Transaction done = transactionTemplate.execute(st -> {
            Transaction x = transactionRepository.findByIdForUpdate(transactionId).orElse(null);
            if (x == null || x.getStatus() != TransactionStatus.REFUND_PENDING) return null;
            userWallet.refundForTransaction(x.getUserId(), x.getId(), x.getTotalChargedValue(), "Refund: " + walletNote(x));
            x.setStatus(TransactionStatus.REFUNDED);
            transactionRepository.save(x);
            recordAction(x.getId(), "REFUND_SENT", null, null, "Refunded to the customer's DeenWallet balance");
            return x;
        });
        if (done != null) {
            notifyUser(done, "TRANSACTION_REFUNDED", "CREDIT - Refund sent",
                    "Your money for transfer " + done.getTransactionCode() + " has been returned to your DeenWallet balance.");
            if (done.getPaymentRequestId() == null) userWallet.emailRefund(done.getUserId(), done.getTotalChargedValue(), "Refund: " + walletNote(done));
        }
    }

    /**
     * Refund of a mobile-money transfer into the customer's DeenWallet balance. The money was collected into the MAIN account, but every
     * balance must be covered by the DeenWallet (customers) account, so it is moved there FIRST (a fixed idempotency key, so a retry never
     * moves it twice). Only when Monime says the move is completed is the balance credited, once. If the move is rejected, the refund is rolled back,
     * nothing is credited, and an admin is alerted.
     */
    private void refundMainToWallet(Transaction t) {
        final UUID id = t.getId();
        final long amount = walletRefundAmount(t);
        if (amount <= 0) {
            rollbackRefund(id, "The refund amount could not be worked out safely from the saved fees.");
            return;
        }
        final String main = monimeProperties.defaultFinancialAccountId();
        final String wallet = userWallet.walletAccountId();
        if (main == null || main.isBlank() || wallet == null || wallet.isBlank()) {
            log.warn("Refund of {} waits: the main or the DeenWallet account is not set up on the server", t.getTransactionCode());
            return;
        }
        String transferId = t.getRefundPayoutId();   // for this kind of refund it holds the id of the move between our two accounts
        InternalTransferResult made = null;
        if (transferId == null) {
            try {
                made = monimeClient.createInternalTransfer(
                        CreateInternalTransferRequest.of(new Money(t.getAmountCurrency(), amount), main.trim(), wallet.trim(),
                                "Refund to DeenWallet balance " + t.getTransactionCode()),
                        "refundfund-" + id + (t.getRefundAttempt() > 0 ? "-" + t.getRefundAttempt() : ""));
            } catch (org.springframework.web.client.ResourceAccessException e) {
                log.warn("Moving the refund of {} to the DeenWallet account timed out; will retry", t.getTransactionCode());
                return;
            } catch (org.springframework.web.client.RestClientResponseException e) {
                int status = e.getStatusCode().value();
                if (status == 429 || status == 408 || status == 409 || status >= 500) {
                    log.warn("Transient failure moving the refund of {} (HTTP {}); will retry", t.getTransactionCode(), status);
                    return;
                }
                rollbackRefund(id, "The provider rejected moving the refund to the DeenWallet account (HTTP " + status + "): " + e.getResponseBodyAsString());
                return;
            }
            if (made == null || made.id() == null || made.id().isBlank()) {
                log.warn("Moving the refund of {} returned no transfer id; will retry with the same key", t.getTransactionCode());
                return;
            }
            final String savedId = made.id();
            transactionTemplate.executeWithoutResult(st ->
                    transactionRepository.findByIdForUpdate(id).ifPresent(x -> {
                        if (x.getStatus() == TransactionStatus.REFUND_PENDING && x.getRefundPayoutId() == null) {
                            x.setRefundPayoutId(savedId);
                            transactionRepository.save(x);
                        }
                    }));
            transferId = savedId;
        }
        String state = made != null && made.status() != null ? made.status().toLowerCase() : "";
        if (!state.equals("completed") && !isFailedState(state)) {
            try {
                InternalTransferResult now = monimeClient.getInternalTransfer(transferId);
                state = now == null || now.status() == null ? "" : now.status().toLowerCase();
            } catch (org.springframework.web.client.RestClientResponseException | org.springframework.web.client.ResourceAccessException e) {
                return;   // try again next run
            }
        }
        if (state.equals("completed")) {
            finishWalletRefund(id, amount);
        } else if (isFailedState(state)) {
            rollbackRefund(id, "Moving the refund to the DeenWallet account ended as " + state + ".");
        }   // otherwise it is still being processed: the scheduler looks again
    }

    private static boolean isFailedState(String s) {
        return s.equals("failed") || s.equals("rejected") || s.equals("canceled") || s.equals("cancelled");
    }

    /** Credits the balance once (the wallet entry is keyed by the transfer) and marks the transfer Refunded, in one database transaction. Then tells the customer. */
    private void finishWalletRefund(UUID id, long amount) {
        Transaction done = transactionTemplate.execute(st -> {
            Transaction x = transactionRepository.findByIdForUpdate(id).orElse(null);
            if (x == null || x.getStatus() != TransactionStatus.REFUND_PENDING) return null;
            userWallet.refundForTransaction(x.getUserId(), x.getId(), amount, "Refund: " + walletNote(x));
            x.setStatus(TransactionStatus.REFUNDED);
            transactionRepository.save(x);
            recordAction(x.getId(), "REFUND_SENT", null, null, "Refunded SLE " + display(amount) + " to the customer's DeenWallet balance (automatic: the payout failed)");
            return x;
        });
        if (done == null) return;
        long fee = done.getMonimeDepositFeeValue() == null ? 0L : done.getMonimeDepositFeeValue();
        notifyUser(done, "TRANSACTION_REFUNDED", "Transfer failed - money returned",
                "Transfer " + done.getTransactionCode() + " could not be delivered. SLE " + display(amount) + " has been returned to your DeenWallet account.");
        userRepository.findById(done.getUserId()).ifPresent(u ->
                emailService.sendTransferRefundedToWalletEmail(u.getEmail(), done.getTransactionCode(), recipientLabel(done),
                        display(done.getTotalChargedValue()), display(fee), display(amount), done.getFailureReason()));
    }

    private void resolveRefundPayout(Transaction t) {
        if (t.getRefundPayoutId() == null || t.getStatus() != TransactionStatus.REFUND_PENDING) return;
        PayoutResult p;
        try {
            p = monimeClient.getPayout(t.getRefundPayoutId());
        } catch (org.springframework.web.client.RestClientResponseException
                 | org.springframework.web.client.ResourceAccessException e) {
            return; // try again next run
        }
        if (p == null || p.status() == null) return;
        String st = p.status().toLowerCase();
        if (st.equals("completed")) {
            transactionTemplate.executeWithoutResult(x ->
                    transactionRepository.findByIdForUpdate(t.getId()).ifPresent(tx -> {
                        if (tx.getStatus() != TransactionStatus.REFUND_PENDING) return;
                        tx.setStatus(TransactionStatus.REFUNDED);
                        transactionRepository.save(tx);
                        recordAction(tx.getId(), "REFUND_SENT", null, null, "Refund payout " + tx.getRefundPayoutId() + " completed");
                        notifyUser(tx, "TRANSACTION_REFUNDED", "Refund sent",
                                "Your money for transfer " + tx.getTransactionCode() + " has been refunded.");
                        if (tx.getPaymentRequestId() == null) userRepository.findById(tx.getUserId()).ifPresent(u ->
                                emailService.sendRefundCompletedEmail(u.getEmail(), tx.getTransactionCode(),
                                        display(refundAmount(tx)), tx.getSourcePhone()));
                    }));
        } else if (st.equals("failed") || st.equals("rejected") || st.equals("canceled") || st.equals("cancelled")) {
            rollbackRefund(t.getId(), "Refund payout " + t.getRefundPayoutId() + " ended as " + st);
        }
    }

    /**
     * A refund that did not go through (for example the Monime balance was too low, or the provider refused the number) is rolled back:
     * the transfer returns to "Failed payout", nothing is marked refunded, and an admin can press Refund again once it is fixed.
     * The next try uses a new provider key, so the provider does not answer with the old failed result.
     */
    private void rollbackRefund(UUID transactionId, String detail) {
        transactionTemplate.executeWithoutResult(x ->
                transactionRepository.findByIdForUpdate(transactionId).ifPresent(tx -> {
                    if (tx.getStatus() != TransactionStatus.REFUND_PENDING) return;
                    tx.setStatus(TransactionStatus.PAYOUT_FAILED);
                    tx.setRefundPayoutId(null);
                    tx.setRefundAttempt(tx.getRefundAttempt() + 1);
                    if (tx.getRefundAttempt() >= 3) tx.setRefundDestination(null);   // after three tries an admin decides
                    transactionRepository.save(tx);
                    recordAction(tx.getId(), "REFUND_FAILED", null, null, detail + " The refund was rolled back; no refund was sent.");
                    adminAlerts.notifyAdmins(null, "failed-payouts", "REFUND_REVIEW", "Refund did not go through",
                            "The refund for " + tx.getTransactionCode() + " could not be sent and was rolled back. Check the Monime balance, then open Failed Payouts and refund again.");
                    log.error("ALERT refund rolled back for transaction {} ({}): {}", tx.getTransactionCode(), tx.getId(), detail);
                    notifyUser(tx, "TRANSACTION_REFUND_REVIEW", "Refund delayed",
                            "Your refund for transfer " + tx.getTransactionCode() + " is delayed. Your money is safe and we will send it as soon as we can.");
                }));
    }

    private void notifyUser(Transaction t, String type, String title, String message) {
        if (t.getPaymentRequestId() != null) return;   // payment link: the refund goes to the payer, not the owner
        notificationService.create(t.getUserId(), type, title, message, t.getId(), t.getTransactionCode());
        pushNotificationService.sendToUser(t.getUserId(), title, message,
                Map.of("type", type, "transactionId", t.getId().toString()));
    }

    /**
     * Reconciles payouts when the webhook connection is interrupted. Monime's payout
     * resource is authoritative; this is intentionally sparse (only PAYING_OUT rows
     * older than two minutes) so it does not create continuous Monime traffic.
     */
    public void reconcilePayout(String payoutId) {
        // Do not hold a database transaction while calling Monime. The reconciliation
        // request can be slow during an outage; the final state update methods below
        // acquire their own short transaction/row lock.
        Optional<Transaction> maybeTransaction =
                transactionRepository.findByMonimePayoutId(payoutId);
        if (maybeTransaction.isEmpty()) return;

        Transaction transaction = maybeTransaction.get();
        if (transaction.getStatus() != TransactionStatus.PAYING_OUT) return;

        PayoutResult payout;
        try {
            payout = monimeClient.getPayout(payoutId);
        } catch (org.springframework.web.client.RestClientResponseException e) {
            log.warn("Could not reconcile payout {} for transaction {}: HTTP {}",
                    payoutId, transaction.getTransactionCode(), e.getStatusCode().value());
            return;
        } catch (org.springframework.web.client.ResourceAccessException e) {
            log.warn("Could not reconcile payout {} for transaction {}: connection failure",
                    payoutId, transaction.getTransactionCode());
            return;
        }

        if (payout == null || payout.status() == null) return;

        if ("completed".equalsIgnoreCase(payout.status())) {
            transactionTemplate.executeWithoutResult(st -> handlePayoutCompleted(payoutId));
        } else if ("failed".equalsIgnoreCase(payout.status())
                || "rejected".equalsIgnoreCase(payout.status())
                || "canceled".equalsIgnoreCase(payout.status())) {
            String reason = payout.failureDetail() != null ? payout.failureDetail().message() : null;
            transactionTemplate.executeWithoutResult(st -> handlePayoutFailed(payoutId, reason));
        }
    }

    // Failed payout recovery (resend / refund), called by AdminPayoutController.

    /**
     * Before resending or refunding, make sure the earlier payout really did fail at Monime. Our own
     * PAYOUT_FAILED can come from a webhook; paying the recipient AND refunding the sender would be a
     * double spend. If Monime cannot be reached, refuse: a human can try again in a minute.
     */
    private void assertPreviousPayoutFailed(Transaction t) {
        if (t.getMonimePayoutId() == null) return; // never created at Monime (definite rejection)
        PayoutResult p;
        try {
            p = monimeClient.getPayout(t.getMonimePayoutId());
        } catch (org.springframework.web.client.RestClientResponseException
                 | org.springframework.web.client.ResourceAccessException e) {
            throw new IllegalStateException("Could not verify the earlier payout with the payment provider. Please try again in a minute.");
        }
        String st = p == null || p.status() == null ? "unknown" : p.status().toLowerCase();
        if (!(st.equals("failed") || st.equals("rejected") || st.equals("canceled") || st.equals("cancelled"))) {
            throw new IllegalStateException("The earlier payout is not failed at the payment provider (status: "
                    + st + "). Nothing was changed, to avoid paying twice.");
        }
    }

    /** Admin button "Send again": retry the payout to the recipient with a fresh idempotency key. */
    public Transaction adminResendPayout(UUID transactionId, UUID adminId, String adminEmail) {
        safety.requireOpenForAdmins();
        Transaction current = transactionRepository.findById(transactionId)
                .orElseThrow(() -> new IllegalArgumentException("Transaction not found"));
        if (current.getServiceType() != TransactionServiceType.WAEC_RESULT_PIN && !payoutAmountsConsistent(current)) {
            throw new IllegalStateException("This transfer failed an internal safety check (amounts do not add up). Do not resend it; refund it or ask the developer to check it.");
        }
        if (current.getStatus() != TransactionStatus.PAYOUT_FAILED) {
            throw new IllegalStateException("Only a failed payout can be sent again (current status: " + current.getStatus() + ").");
        }
        if (current.getServiceType() == TransactionServiceType.WAEC_RESULT_PIN) {
            // WAEC rows have no payout to resend: "Send again" retries the pin sale and delivery.
            transactionTemplate.executeWithoutResult(st -> {
                Transaction t = transactionRepository.findByIdForUpdate(transactionId)
                        .orElseThrow(() -> new IllegalArgumentException("Transaction not found"));
                if (t.getStatus() != TransactionStatus.PAYOUT_FAILED) {
                    throw new IllegalStateException("This purchase was already handled (status: " + t.getStatus() + ").");
                }
                t.setPayoutAttempt(t.getPayoutAttempt() + 1);
                t.setStatus(TransactionStatus.PAID_IN);
                t.setFailureReason(null);
                transactionRepository.save(t);
                recordAction(transactionId, "RESEND", adminId, adminEmail, "WAEC pin sale retry");
                completeWaecPurchase(t);
            });
            return transactionRepository.findById(transactionId).orElseThrow();
        }
        assertPreviousPayoutFailed(current);

        // Step 1: claim under a row lock. A second click or second admin loses the race here.
        transactionTemplate.executeWithoutResult(st -> {
            Transaction t = transactionRepository.findByIdForUpdate(transactionId)
                    .orElseThrow(() -> new IllegalArgumentException("Transaction not found"));
            if (t.getStatus() != TransactionStatus.PAYOUT_FAILED) {
                throw new IllegalStateException("This payout was already handled (status: " + t.getStatus() + ").");
            }
            String previous = t.getMonimePayoutId();
            t.setPayoutAttempt(t.getPayoutAttempt() + 1);
            t.setStatus(TransactionStatus.PAYING_OUT);
            t.setMonimePayoutId(null);
            t.setFailureReason(null);
            transactionRepository.save(t);
            recordAction(transactionId, "RESEND", adminId, adminEmail,
                    "Attempt " + t.getPayoutAttempt() + (previous != null ? "; previous payout " + previous : ""));
        });

        // Step 2: submit. Definite rejection => back to PAYOUT_FAILED (recorded, customer not re-emailed).
        // Ambiguous failure => stays PAYING_OUT; resumeInterruptedPayouts retries with the SAME key.
        try {
            transactionTemplate.executeWithoutResult(st -> {
                Transaction t = transactionRepository.findByIdForUpdate(transactionId).orElseThrow();
                if (t.getStatus() != TransactionStatus.PAYING_OUT || t.getMonimePayoutId() != null) return;
                CreatePayoutRequest req = buildPayoutRequest(t);
                if (req == null) { moveToPayoutFailed(t, "Destination account details are missing."); return; }
                submitPayout(t, req);
            });
        } catch (RuntimeException e) {
            log.warn("Resend of {} is pending (provider did not answer clearly): {}", transactionId, e.toString());
        }
        return transactionRepository.findById(transactionId).orElseThrow();
    }

    /** Admin button "Refund": send the money back to the number that paid. Never automatic. */
    public Transaction adminRequestRefund(UUID transactionId, UUID adminId, String adminEmail, String note, String refundPhone, String refundProviderId) {
        safety.requireOpenForAdmins();
        Transaction current = transactionRepository.findById(transactionId)
                .orElseThrow(() -> new IllegalArgumentException("Transaction not found"));
        if (current.getStatus() != TransactionStatus.PAYOUT_FAILED) {
            throw new IllegalStateException("Only a failed payout can be refunded (current status: " + current.getStatus() + ").");
        }
        if (CARD_MARKER.equals(current.getSourcePhone())) {
            throw new IllegalStateException("This was paid by card, so it cannot be refunded to a phone number. Retry the payout, or refund the card from the Monime dashboard.");
        }
        if (isCheckoutWithdrawal(current.getSourcePhone())) {
            throw new IllegalStateException("This was paid from a bank account or card, so it cannot be refunded to a phone number. Retry the payout, or refund the payment from the Monime dashboard.");
        }
        // The refund goes to the paying number. When the provider did not report it, or the customer says the money came from another
        // number, the admin types the exact number (and network) the customer gave, and the refund goes there.
        final boolean walletFunded = isWalletFunded(current);
        final boolean override = !walletFunded && refundPhone != null && !refundPhone.isBlank();
        final String newPhone = override ? refundPhone.trim().replaceAll("[\\s-]", "") : null;
        final String newProvider = override ? (refundProviderId == null ? "" : refundProviderId.trim()) : null;
        if (override) {
            if (!newPhone.matches("^\\+232\\d{8}$")) throw new IllegalArgumentException("Enter the refund number as +232XXXXXXXX.");
            if (!"m17".equals(newProvider) && !"m18".equals(newProvider)) throw new IllegalArgumentException("Choose Orange Money or Africell Money for the refund number.");
        } else if (!walletFunded && (isPayerUnknown(current.getSourcePhone()) || PAYER_UNKNOWN_PROVIDER.equals(current.getSourceProviderId()))) {
            throw new IllegalStateException("The number that paid is not known for this payment (the provider did not report it). Ask the customer for the exact number the money came from, type it in the refund number box, and refund again.");
        }
        assertPreviousPayoutFailed(current);

        transactionTemplate.executeWithoutResult(st -> {
            Transaction t = transactionRepository.findByIdForUpdate(transactionId)
                    .orElseThrow(() -> new IllegalArgumentException("Transaction not found"));
            if (t.getStatus() != TransactionStatus.PAYOUT_FAILED) {
                throw new IllegalStateException("This payout was already handled (status: " + t.getStatus() + ").");
            }
            String was = isPayerUnknown(t.getSourcePhone()) ? "not known" : mask(t.getSourcePhone());
            if (override) {
                t.setSourcePhone(newPhone);
                t.setSourceProviderId(newProvider);
            }
            t.setRefundDestination(null);   // an admin refund always goes to the paying number
            t.setStatus(TransactionStatus.REFUND_PENDING);
            transactionRepository.save(t);
            recordAction(transactionId, "REFUND", adminId, adminEmail,
                    "Refund of SLE " + display(refundAmount(t)) + " to " + (isWalletFunded(t) ? "the DeenWallet balance" : mask(t.getSourcePhone()))
                            + (override ? " (number typed by the admin; the number on record was " + was + ")" : "")
                            + (note == null || note.isBlank() ? "" : "; note: " + note.trim()));
        });

        Transaction t = transactionRepository.findById(transactionId).orElseThrow();
        if (t.getPaymentRequestId() == null && !isWalletFunded(t)) userRepository.findById(t.getUserId()).ifPresent(u ->
                emailService.sendRefundInitiatedEmail(u.getEmail(), t.getTransactionCode(),
                        display(refundAmount(t)), t.getSourcePhone()));
        try {
            processRefund(transactionId);
        } catch (RuntimeException e) {
            log.warn("Refund for {} will be completed by the scheduler: {}", transactionId, e.toString());
        }
        return transactionRepository.findById(transactionId).orElseThrow();
    }

    public List<PayoutRecoveryAction> recoveryHistory(UUID transactionId) {
        return recoveryActions.findByTransactionIdOrderByCreatedAtDesc(transactionId);
    }

    private String normalizeFailureReason(String reason, String fallback) {
        if (reason == null || reason.isBlank()) return fallback;
        String clean = reason.trim().replaceAll("\\s+", " ");
        return clean.length() > 1000 ? clean.substring(0, 1000) : clean;
    }

}