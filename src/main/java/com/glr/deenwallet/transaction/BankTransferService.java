package com.glr.deenwallet.transaction;

import com.glr.deenwallet.monime.BankResult;
import com.glr.deenwallet.monime.MonimeBankListResponse;
import com.glr.deenwallet.monime.MonimeClient;
import com.glr.deenwallet.monime.ProviderKycResult;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.client.ResourceAccessException;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Bank transfer helper: lists Sierra Leone banks from Monime (cached) and verifies a bank account holder name
 * before a transfer. A successful verification gives the app a short-lived, single-use ticket that is
 * checked again when the customer confirms the transfer.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BankTransferService {

    private static final String SIERRA_LEONE = "SL";
    private static final Duration BANK_CACHE_TTL = Duration.ofMinutes(10);

    private final MonimeClient monimeClient;

    // Bank list cache, refreshed after BANK_CACHE_TTL.
    private volatile BankCache cache;
    // One-time verification tickets by token. Held in memory only, so they are lost on restart.
    private final Map<String, VerificationTicket> verificationTickets = new ConcurrentHashMap<>();
    private static final Duration VERIFICATION_TICKET_TTL = Duration.ofMinutes(5);

    /** Recently verified accounts, so re-checking the same account does not call Monime again. */
    private static final Duration VERIFIED_HOLDER_TTL = Duration.ofMinutes(10);
    private final Map<String, CachedHolder> verifiedHolders = new ConcurrentHashMap<>();

    private record CachedHolder(String holderName, Instant expiresAt) {}

    /**
     * Reads Monime's bank directory only when the cache is stale. The UI therefore
     * does not trigger a Monime read on every render or every keystroke.
     */
    public List<BankOptionResponse> listAvailableBanks() {
        List<BankResult> banks = getCachedBanks();
        return banks.stream()
                .map(bank -> new BankOptionResponse(
                        bank.providerId(),
                        bank.name(),
                        true,                          // every listed bank gets the name lookup
                        canReceiveTransfers(bank),     // active and canPayTo: selectable, otherwise shown as unavailable
                        BankLogos.findLogoUrl(bank.name())))
                .toList();
    }

    /**
     * Looks up the account holder name and returns a single-use ticket token for confirming the transfer.
     * The ticket is tied to this customer, bank and account number and expires after 5 minutes.
     */
    public BankAccountVerificationResponse verifyAccount(UUID userId, String providerId, String accountNumber) {
        String normalizedProvider = normalizeProvider(providerId);
        String normalizedAccount = normalizeAccountNumber(accountNumber);
        BankResult bank = findAvailableBank(normalizedProvider);

        // Reject numbers that cannot be valid for this bank before spending a Monime call.
        BankAccountFormat.validate(bank.name(), normalizedAccount);

        String cacheKey = userId + "|" + normalizedProvider + "|" + normalizedAccount;
        String holderName = null;
        CachedHolder cached = verifiedHolders.get(cacheKey);
        if (cached != null && cached.expiresAt().isAfter(Instant.now())) {
            holderName = cached.holderName();
        } else {
            ProviderKycResult kyc = lookupKyc(normalizedProvider, bank.name(), normalizedAccount);
            if (kyc == null || kyc.account() == null) {
                throw new IllegalArgumentException("The bank account could not be verified.");
            }
            holderName = kyc.account().holderName();
            if (holderName == null || holderName.isBlank()) {
                throw new IllegalArgumentException("The bank account was found, but no account holder name was returned.");
            }
            verifiedHolders.put(cacheKey, new CachedHolder(holderName.trim().replaceAll("\\s+", " "),
                    Instant.now().plus(VERIFIED_HOLDER_TTL)));
        }

        String cleanHolderName = holderName.trim().replaceAll("\\s+", " ");
        purgeExpiredTickets();
        String token = UUID.randomUUID().toString();
        verificationTickets.put(token, new VerificationTicket(
                userId, bank.providerId(), bank.name(), normalizedAccount, cleanHolderName, Instant.now().plus(VERIFICATION_TICKET_TTL)));

        return new BankAccountVerificationResponse(
                true,
                true,
                bank.providerId(),
                bank.name(),
                normalizedAccount,
                cleanHolderName,
                "Bank account verified successfully.",
                token
        );
    }

    /**
     * Calls Monime's KYC lookup once, with a short timeout, so the customer is never left
     * waiting on a slow bank. A slow or failing bank is reported as "unavailable, check
     * back later".
     *
     * Only 400, 404 and 422 mean the account number is not valid for this bank. Anything
     * else (401/403 bad credentials, 429 rate limit, 5xx, timeouts) is a problem on our side or
     * at Monime and must not be reported to the customer as a wrong account number.
     */
    private ProviderKycResult lookupKyc(String providerId, String bankName, String accountNumber) {
        try {
            return monimeClient.getProviderKyc(providerId, accountNumber);
        } catch (HttpClientErrorException ex) {
            int status = ex.getStatusCode().value();
            if (status == 400 || status == 404 || status == 422) {
                log.warn("Monime KYC lookup rejected for provider={} status={}",
                        providerId, status);
                throw new IllegalArgumentException(
                        "The selected bank could not verify this account number. Check the account number and selected bank, then try again.");
            }
            log.error("Monime KYC lookup failed (not an account problem) provider={} status={}",
                    providerId, status);
            throw new BankKycUnavailableException(unavailableMessage(bankName), ex);
        } catch (RestClientResponseException | ResourceAccessException ex) {
            // 5xx from Monime (for example upstream_timeout) or our short timeout expiring.
            log.warn("Monime bank KYC unavailable for provider={} ({})",
                    providerId, ex.getMessage());
            throw new BankKycUnavailableException(unavailableMessage(bankName), ex);
        }
    }

    /** Removes expired tickets and cached holder names so the maps do not grow without limit. */
    private void purgeExpiredTickets() {
        Instant now = Instant.now();
        verificationTickets.values().removeIf(t -> t.expiresAt().isBefore(now));
        verifiedHolders.values().removeIf(h -> h.expiresAt().isBefore(now));
    }

    /**
     * Checks and uses up a verification ticket when the customer confirms a transfer. The ticket is removed
     * on first use, so it cannot be replayed, and must match the same customer, bank and account number.
     */
    public BankAccountVerificationResponse consumeVerification(UUID userId, String token, String providerId, String accountNumber) {
        if (token == null || token.isBlank()) {
            throw new IllegalArgumentException("Bank account verification is required.");
        }

        VerificationTicket ticket = verificationTickets.remove(token);
        if (ticket == null || ticket.expiresAt().isBefore(Instant.now())) {
            throw new IllegalArgumentException("Bank account verification has expired. Please verify the account again.");
        }

        String normalizedAccount = normalizeAccountNumber(accountNumber);
        String normalizedProvider = normalizeProvider(providerId);
        if (!ticket.userId().equals(userId)
                || !ticket.providerId().equals(normalizedProvider)
                || !ticket.accountNumber().equals(normalizedAccount)) {
            throw new IllegalArgumentException("Bank account verification does not match the selected account.");
        }

        return new BankAccountVerificationResponse(
                true,
                true,
                ticket.providerId(),
                ticket.bankName(),
                ticket.accountNumber(),
                ticket.holderName(),
                "Bank account verification confirmed.",
                null
        );
    }

    /** Any bank Monime lists, whether or not it is currently available. */
    public BankResult findListedBank(String providerId) {
        String normalized = normalizeProvider(providerId);
        return getCachedBanks().stream()
                .filter(b -> normalized.equals(b.providerId()))
                .findFirst()
                .orElseThrow(() -> new BankKycUnavailableException(unavailableMessage(null)));
    }

    /**
     * The bank, only if Monime reports it as active and able to receive payouts. Used by the
     * name lookup and when a transfer is confirmed, so a bank shown as unavailable in the
     * picker is also refused here, with the "check back later" message.
     */
    public BankResult findAvailableBank(String providerId) {
        BankResult bank = findListedBank(providerId);
        if (!canReceiveTransfers(bank)) {
            throw new BankKycUnavailableException(unavailableMessage(bank.name()));
        }
        return bank;
    }

    static String unavailableMessage(String bankName) {
        String who = (bankName == null || bankName.isBlank()) ? "This bank" : bankName;
        return who + " is currently unavailable. Please check back later or choose a different bank.";
    }

    /** Trims the account number and checks it is digits only and not too long. */
    public static String normalizeAccountNumber(String accountNumber) {
        String normalized = BankAccountFormat.normalize(accountNumber);
        if (!BankAccountFormat.isDigitsOnly(normalized) || normalized.length() > BankAccountFormat.MAX_DIGITS) {
            throw new IllegalArgumentException(
                    "Account numbers have " + BankAccountFormat.MIN_DIGITS + " to "
                            + BankAccountFormat.MAX_DIGITS + " digits (numbers only).");
        }
        return normalized;
    }

    private String normalizeProvider(String providerId) {
        if (providerId == null || providerId.isBlank()) {
            throw new IllegalArgumentException("Bank provider is required.");
        }
        return providerId.trim();
    }

    /**
     * The banks Monime really accepts as a payout destination. Its bank list can say canPayTo for banks that the payout step then
     * refuses ("providerId: value must be one of ..."), so a transfer to them would fail after the customer had paid.
     * Nothing is fixed in advance: every bank Monime lists as active and canPayTo is offered (so a bank Monime adds, such as Zenith, appears
     * by itself). When a refusal names the accepted banks, that list is used for the next 30 minutes and then forgotten, so banks Monime
     * adds later come back without a restart.
     */
    private static volatile java.util.Set<String> payoutBanks = java.util.Set.of();
    private static volatile long payoutBanksAt = 0L;
    private static final long PAYOUT_BANKS_TTL_MS = 30L * 60L * 1000L;

    private static final java.util.regex.Pattern ACCEPTED_BANKS =
            java.util.regex.Pattern.compile("value must be one of ((?:\\\\?\"slb\\d+\\\\?\"(?:, )?)+)");

    /** Reads Monime's refusal text; when it lists the accepted banks, remembers them so other banks are shown as unavailable. */
    static void learnPayoutBanks(String monimeBody) {
        if (monimeBody == null) return;
        java.util.regex.Matcher m = ACCEPTED_BANKS.matcher(monimeBody);
        if (!m.find()) return;
        java.util.Set<String> found = new java.util.HashSet<>();
        java.util.regex.Matcher id = java.util.regex.Pattern.compile("slb\\d+").matcher(m.group(1));
        while (id.find()) found.add(id.group());
        if (!found.isEmpty()) { payoutBanks = java.util.Set.copyOf(found); payoutBanksAt = System.currentTimeMillis(); }
    }

    /** A bank can receive transfers when Monime says it is active and canPayTo and its payout step accepts it. Name lookup support is not required. */
    private boolean canReceiveTransfers(BankResult bank) {
        return bank != null
                && acceptedByPayout(bank.providerId())
                && bank.status() != null && bank.status().active()
                && bank.featureSet() != null
                && bank.featureSet().payout() != null
                && bank.featureSet().payout().canPayTo();
    }

    private static boolean acceptedByPayout(String providerId) {
        java.util.Set<String> learned = payoutBanks;
        if (learned.isEmpty() || System.currentTimeMillis() - payoutBanksAt > PAYOUT_BANKS_TTL_MS) return true;
        return learned.contains(providerId);
    }

    /** True when Monime supports account name lookup for this bank. Only used for logging. */
    private boolean canVerify(BankResult bank) {
        return bank != null
                && bank.featureSet() != null
                && bank.featureSet().kycVerification() != null
                && bank.featureSet().kycVerification().canVerifyAccount();
    }

    /** Returns the cached Sierra Leone bank list, reloading all pages from Monime when the cache is stale. */
    private List<BankResult> getCachedBanks() {
        BankCache current = cache;
        if (current != null && current.isFresh()) {
            return current.banks();
        }

        synchronized (this) {
            current = cache;
            if (current != null && current.isFresh()) {
                return current.banks();
            }

            List<BankResult> loaded = new ArrayList<>();
            String after = null;
            do {
                MonimeBankListResponse page = monimeClient.listBanks(SIERRA_LEONE, after);
                if (page == null || !page.success()) {
                    throw new IllegalStateException("Could not load the bank list from Monime.");
                }
                if (page.result() != null) loaded.addAll(page.result());
                after = page.pagination() == null ? null : page.pagination().next();
            } while (after != null && !after.isBlank());

            // Keep every Sierra Leone bank Monime lists. Availability is decided per bank:
            // canReceiveTransfers is checked later, when the customer confirms a transfer.
            List<BankResult> available = loaded.stream()
                    .filter(bank -> SIERRA_LEONE.equalsIgnoreCase(bank.country()))
                    .sorted(Comparator.comparing(BankResult::name, String.CASE_INSENSITIVE_ORDER))
                    .toList();

            available.forEach(b -> log.info("Monime bank {} ({}): active={} canPayTo={} canVerifyAccount={}",
                    b.providerId(), b.name(),
                    b.status() != null && b.status().active(),
                    b.featureSet() != null && b.featureSet().payout() != null && b.featureSet().payout().canPayTo(),
                    canVerify(b)));
            cache = new BankCache(available, Instant.now());
            return available;
        }
    }

    private record VerificationTicket(
            UUID userId,
            String providerId,
            String bankName,
            String accountNumber,
            String holderName,
            Instant expiresAt
    ) {}

    private record BankCache(List<BankResult> banks, Instant loadedAt) {
        boolean isFresh() {
            return loadedAt.plus(BANK_CACHE_TTL).isAfter(Instant.now());
        }
    }
}