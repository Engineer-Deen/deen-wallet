package com.glr.deenwallet.kyc;

import com.glr.deenwallet.transaction.TransactionRepository;
import com.glr.deenwallet.transaction.TransactionServiceType;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Locale;
import java.util.UUID;

/**
 * Daily conversion limits that depend on the customer's identity verification.
 *
 * One general daily transaction limit is shared by all services (mobile money, bank transfer, WAEC result pins, send abroad, crypto):
 * - Not ID-verified: SLE 1,000 per day in total.
 * - ID-verified (KYC): SLE 100,000 per day in total.
 * - The DeenWallet balance can hold at most SLE 20,000 (not verified) or SLE 200,000 (verified).
 * - WAEC result pins count toward the limit (the pin price), verified or not.
 *
 * A "day" is the calendar day in Freetown (UTC+0), so the limit resets at midnight.
 * Cancelled, failed and refunded transfers do not use up the limit. All amounts are minor units (SLE x 100).
 * The limits can be changed with the environment variables below without changing code.
 */
@Service
public class KycLimitService {

    public static final ZoneId ZONE = ZoneId.of("Africa/Freetown");

    @Value("${KYC_DAILY_LIMIT_BASIC_MINOR:100000}")
    private long basicMinor;

    @Value("${KYC_DAILY_LIMIT_VERIFIED_MINOR:10000000}")
    private long verifiedMinor;

    @Value("${KYC_MAX_BALANCE_BASIC_MINOR:2000000}")
    private long maxBalanceBasicMinor;

    @Value("${KYC_MAX_BALANCE_VERIFIED_MINOR:20000000}")
    private long maxBalanceVerifiedMinor;

    @PersistenceContext
    private EntityManager em;

    private final TransactionRepository transactions;
    private final KycSubmissionRepository submissions;

    public KycLimitService(TransactionRepository transactions, KycSubmissionRepository submissions) {
        this.transactions = transactions;
        this.submissions = submissions;
    }

    public record Snapshot(boolean verified, KycDtos.LimitView mobileMoney, KycDtos.LimitView bank) { }

    public boolean isVerified(UUID userId) {
        return submissions.existsByUserIdAndStatus(userId, KycStatus.APPROVED);
    }

    public long verifiedDailyLimitMinor() {
        return verifiedMinor;
    }

    public long verifiedMaxBalanceMinor() {
        return maxBalanceVerifiedMinor;
    }

    /** The most a DeenWallet balance may hold for this customer. */
    public long maxBalanceMinor(UUID userId) {
        if (isVerified(userId)) {
            long[] o = override(userId);
            return o != null ? o[1] : maxBalanceVerifiedMinor;
        }
        return maxBalanceBasicMinor;
    }

    /** True when adding addMinor to a balance of currentMinor stays within the most this customer's balance may hold. */
    public boolean hasRoom(UUID userId, long currentMinor, long addMinor) {
        return currentMinor + addMinor <= maxBalanceMinor(userId);
    }

    /** Throws KycLimitExceededException (clear message) when adding addMinor would take the customer's own balance above its maximum. */
    public void enforceBalance(UUID userId, long currentMinor, long addMinor) {
        boolean verified = isVerified(userId);
        long max = maxBalanceMinor(userId);
        if (currentMinor + addMinor <= max) return;
        long room = Math.max(0L, max - currentMinor);
        StringBuilder msg = new StringBuilder("This would take your balance above the most your account can hold, SLE ")
                .append(sle(max)).append(". You can add up to SLE ").append(sle(room)).append(" now.");
        if (!verified) {
            msg.append(" Verify your identity under \"Verify your KYC\" to raise the most your balance can hold to SLE ")
                    .append(sle(maxBalanceVerifiedMinor)).append(".");
        }
        throw new KycLimitExceededException(msg.toString());
    }

    /** The general limit and today's usage for the KYC screen (mobileMoney and bank both carry the same general numbers). */
    public Snapshot snapshot(UUID userId) {
        boolean verified = isVerified(userId);
        KycDtos.LimitView general = bucket(limitFor(userId, verified), usedToday(userId));
        return new Snapshot(verified, general, general);
    }

    /**
     * Throws KycLimitExceededException (HTTP 400 with a clear message) if this conversion would take the
     * customer over today's general limit. It is meant to run inside the same per-user lock that creates the transaction.
     */
    public void enforce(UUID userId, TransactionServiceType type, long minorUnits) {
        if (type != TransactionServiceType.MOBILE_MONEY && type != TransactionServiceType.BANK_TRANSFER
                && type != TransactionServiceType.WALLET_RECEIVE && type != TransactionServiceType.WAEC_RESULT_PIN) {
            return;
        }
        enforceGeneral(userId, minorUnits);
    }

    /** The same general daily limit for any other service (send abroad, crypto). */
    public void enforceGeneral(UUID userId, long minorUnits) {
        boolean verified = isVerified(userId);
        long limit = limitFor(userId, verified);
        long used = usedToday(userId);
        if (used + minorUnits <= limit) return;

        long remaining = Math.max(0L, limit - used);
        StringBuilder msg = new StringBuilder();
        if (remaining == 0L) {
            msg.append("Daily transaction limit reached. ");
        } else {
            msg.append("This amount is above what is left of your daily transaction limit. ");
        }
        if (verified) {
            msg.append("Your daily transaction limit is SLE ").append(sle(limit))
                    .append(" and you have SLE ").append(sle(remaining))
                    .append(" left today. It resets at midnight.");
        } else {
            msg.append("Accounts that are not ID-verified have a daily transaction limit of SLE ").append(sle(limit))
                    .append(" (SLE ").append(sle(remaining)).append(" left today). ");
            boolean pending = submissions.findOpenByUserId(userId)
                    .map(s -> s.getStatus() == KycStatus.PENDING).orElse(false);
            if (pending) {
                msg.append("Your ID verification is being reviewed; once it is approved your limit rises to SLE ")
                        .append(sle(verifiedMinor)).append(" per day.");
            } else {
                msg.append("Verify your identity under \"Verify your KYC\" to raise it to SLE ")
                        .append(sle(verifiedMinor)).append(" per day.");
            }
        }
        throw new KycLimitExceededException(msg.toString());
    }

    /** The daily limit: the basic one, the verified one, or (verified customers only) the one an admin set for this customer. */
    private long limitFor(UUID userId, boolean verified) {
        if (!verified) return basicMinor;
        long[] o = override(userId);
        return o != null ? o[0] : verifiedMinor;
    }

    /** {daily limit, most the balance can hold} an admin set for this customer, or null. */
    @SuppressWarnings("unchecked")
    private long[] override(UUID userId) {
        java.util.List<Object[]> r = em.createNativeQuery("SELECT daily_limit_minor, max_balance_minor FROM limit_profiles WHERE user_id = :u")
                .setParameter("u", userId).getResultList();
        if (r.isEmpty()) return null;
        return new long[] { ((Number) r.get(0)[0]).longValue(), ((Number) r.get(0)[1]).longValue() };
    }

    /** When verification is removed: the customer's own limits and any open request go away, so standard limits apply again. */
    public void clearProfile(UUID userId) {
        em.createNativeQuery("DELETE FROM limit_profiles WHERE user_id = :u").setParameter("u", userId).executeUpdate();
        em.createNativeQuery("UPDATE limit_requests SET status = 'CANCELLED', decided_at = now() WHERE user_id = :u AND status IN ('OPEN', 'SUBMITTED')")
                .setParameter("u", userId).executeUpdate();
    }

    /** Customers who sent details and wait for an admin. */
    @SuppressWarnings("unchecked")
    public java.util.List<UUID> usersWithSubmittedRequest() {
        java.util.List<Object> r = em.createNativeQuery("SELECT user_id FROM limit_requests WHERE status = 'SUBMITTED' ORDER BY submitted_at").getResultList();
        java.util.List<UUID> out = new java.util.ArrayList<>();
        for (Object o : r) out.add(UUID.fromString(String.valueOf(o)));
        return out;
    }

    /** Everything counted today across all services: mobile money, bank, WAEC pins, send abroad and crypto. */
    private long usedToday(UUID userId) {
        Instant since = startOfToday();
        long used = transactions.sumKycCountedAmountSince(userId, TransactionServiceType.MOBILE_MONEY, since)
                + transactions.sumKycCountedAmountSince(userId, TransactionServiceType.BANK_TRANSFER, since)
                + transactions.sumKycCountedAmountSince(userId, TransactionServiceType.WALLET_RECEIVE, since)
                + transactions.sumKycCountedAmountSince(userId, TransactionServiceType.WAEC_RESULT_PIN, since);
        java.sql.Timestamp ts = java.sql.Timestamp.from(since);
        used += scalar("SELECT CAST(COALESCE(SUM(ROUND(send_amount * 100)), 0) AS BIGINT) FROM cross_border_transfers "
                + "WHERE user_id = :u AND created_at >= :s AND status NOT IN ('FAILED','REFUNDED','REFUNDING')", userId, ts);
        used += scalar("SELECT CAST(COALESCE(SUM(amount_minor), 0) AS BIGINT) FROM crypto_orders "
                + "WHERE user_id = :u AND created_at >= :s AND status IN ('CREATED','PENDING','SUCCESSFUL')", userId, ts);
        return used;
    }

    private long scalar(String sql, UUID userId, java.sql.Timestamp since) {
        Object r = em.createNativeQuery(sql).setParameter("u", userId).setParameter("s", since).getSingleResult();
        return r == null ? 0L : ((Number) r).longValue();
    }

    private static KycDtos.LimitView bucket(long limit, long used) {
        return new KycDtos.LimitView(limit, used, Math.max(0L, limit - used));
    }

    static Instant startOfToday() {
        return LocalDate.now(ZONE).atStartOfDay(ZONE).toInstant();
    }

    /** 100000 -> "1,000", 150050 -> "1,500.50". */
    static String sle(long minor) {
        BigDecimal value = BigDecimal.valueOf(minor, 2);
        if (minor % 100 == 0) {
            return String.format(Locale.US, "%,d", minor / 100);
        }
        return String.format(Locale.US, "%,.2f", value);
    }
}
