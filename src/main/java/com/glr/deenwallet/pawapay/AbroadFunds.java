package com.glr.deenwallet.pawapay;

import com.glr.deenwallet.monime.MonimeProperties;
import com.glr.deenwallet.safety.MoneySafetyService;
import com.glr.deenwallet.wallet.WalletMonimeApi;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * The money behind Receive from Abroad. When a payment completes the customer is credited at once, but the money arrives in pawaPay
 * (in the payer's currency) and is moved into the Monime wallet account by hand. This tracks it:
 *   credited to customers through the link  -  moved in by hand so far  =  still to move
 * and, independently, what the Monime wallet account really holds against what all customers' balances add up to.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AbroadFunds {

    @PersistenceContext
    private EntityManager em;

    private final AbroadPaymentRepository payments;
    private final AbroadFundMoveRepository moves;
    private final WalletMonimeApi api;
    private final MonimeProperties props;
    private final MoneySafetyService safety;

    public Map<String, Object> summary() {
        long credited = ((Number) em.createQuery("SELECT COALESCE(SUM(p.receiveMinor), 0) FROM AbroadPayment p WHERE p.status = 'COMPLETED'").getSingleResult()).longValue();
        long moved = moves.totalMoved();
        long owed = ((Number) em.createNativeQuery("SELECT COALESCE(SUM(balance_minor), 0) FROM customer_wallets").getSingleResult()).longValue();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("creditedMinor", credited);
        m.put("movedMinor", moved);
        m.put("toMoveMinor", Math.max(0L, credited - moved));
        m.put("aheadMinor", Math.max(0L, moved - credited));
        m.put("customersOwedMinor", owed);
        String acct = props.walletFinancialAccountId();
        try {
            long bal = api.balanceOfAccount(acct, true);
            m.put("walletBalanceMinor", bal);
            m.put("shortfallMinor", Math.max(0L, owed - bal));
        } catch (RuntimeException e) {
            m.put("walletBalanceMinor", null);
            m.put("shortfallMinor", null);
            m.put("walletError", e.getMessage() == null ? "The balance could not be read." : e.getMessage());
        }
        return m;
    }

    public AbroadFundMove record(UUID adminId, BigDecimal amountSle, String sourceCurrency, BigDecimal sourceAmount, String reference, String note) {
        if (amountSle == null || amountSle.signum() <= 0 || amountSle.scale() > 2 || amountSle.compareTo(new BigDecimal("10000000000")) > 0) {
            throw new IllegalArgumentException("Enter the amount put into Monime in SLE (up to 2 decimals).");
        }
        String cur = sourceCurrency == null ? "" : sourceCurrency.trim().toUpperCase();
        if (!cur.isEmpty() && !cur.matches("^[A-Z]{3}$")) throw new IllegalArgumentException("The currency must be 3 letters, for example GHS.");
        if (cur.isEmpty() ? sourceAmount != null : (sourceAmount == null || sourceAmount.signum() <= 0 || sourceAmount.scale() > 2
                || sourceAmount.compareTo(new BigDecimal("1000000000000")) > 0)) {
            throw new IllegalArgumentException("Give both the currency and the amount that left pawaPay, or neither.");
        }
        AbroadFundMove mv = new AbroadFundMove();
        mv.setId(UUID.randomUUID());
        mv.setAmountMinor(amountSle.movePointRight(2).longValueExact());
        mv.setSourceCurrency(cur.isEmpty() ? null : cur);
        mv.setSourceAmount(cur.isEmpty() ? null : sourceAmount);
        mv.setReference(clip(reference, 120));
        mv.setNote(clip(note, 300));
        mv.setCreatedBy(adminId);
        return moves.save(mv);
    }

    private static String clip(String s, int max) {
        if (s == null) return null;
        String t = s.replaceAll("\\p{Cntrl}", " ").replaceAll("\\s+", " ").trim();
        if (t.isEmpty()) return null;
        return t.length() > max ? t.substring(0, max) : t;
    }

    /** Once an hour: if the wallet account holds less than all customer balances, tell the admins how much to add. */
    @Scheduled(fixedDelay = 60 * 60_000L, initialDelay = 5 * 60_000L)
    public void checkCover() {
        try {
            Map<String, Object> s = summary();
            Object shortfall = s.get("shortfallMinor");
            if (shortfall instanceof Long sf && sf > 0 && ((Number) s.get("creditedMinor")).longValue() > 0) {
                safety.alertOnce("abroad-cover:" + java.time.LocalDate.now(), "ABROAD_FUNDS_NEEDED", "Money to add to the DeenWallet account",
                        "Customers were credited from abroad. The Monime wallet account holds SLE " + BigDecimal.valueOf(((Number) s.get("walletBalanceMinor")).longValue(), 2).toPlainString()
                                + " but customers' balances add up to SLE " + BigDecimal.valueOf(((Number) s.get("customersOwedMinor")).longValue(), 2).toPlainString()
                                + ". Add SLE " + BigDecimal.valueOf(sf, 2).toPlainString() + " (Admin > Receive Abroad > Money to move).");
            }
        } catch (RuntimeException e) {
            log.warn("Could not check the Receive from Abroad funding: {}", e.toString());
        }
    }

}
