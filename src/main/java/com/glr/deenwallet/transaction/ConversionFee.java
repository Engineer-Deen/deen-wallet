package com.glr.deenwallet.transaction;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * DeenWallet's 3% conversion fee, split into three equal 1% parts: the Monime deposit fee, DeenWallet's own
 * revenue and the Monime withdrawal fee. The same structure applies in both directions
 * (Orange Money <-> Africell Money). The apps show only the combined feeValue; the split is for internal
 * accounting and reconciliation. All values are in minor units (100 = SLE 1.00), each part rounded half up.
 */
public record ConversionFee(
        long amountValue,
        long feeValue,
        long monimeDepositFeeValue,
        long deenWalletFeeValue,
        long monimeWithdrawalFeeValue,
        long totalChargedValue
) {

    private static final BigDecimal COMPONENT_RATE = new BigDecimal("0.01");

    /** The total fee percentage (three parts of 1%). Shown to customers by the withdrawal screens. */
    public static final int TOTAL_PERCENT = 3;

    /**
     * A payment link paid with USSD or mobile money costs 2% in total (two of the three 1% parts): the collection part and,
     * when the money goes to a phone or bank, the payout part. When it goes into a DeenWallet balance, the second part is
     * DeenWallet's own revenue.
     * A card payment on a link keeps the full 3% ({@link #calculate(long)}).
     */
    public static ConversionFee linkMobile(long amountValue, boolean toWallet) {
        long part = BigDecimal.valueOf(amountValue).multiply(COMPONENT_RATE)
                .setScale(0, RoundingMode.HALF_UP).longValueExact();
        long fee = part * 2;
        return new ConversionFee(amountValue, fee, part, toWallet ? part : 0L, toWallet ? 0L : part, amountValue + fee);
    }

    public static ConversionFee calculate(long amountValue) {
        BigDecimal amount = BigDecimal.valueOf(amountValue);

        long monimeDeposit = amount.multiply(COMPONENT_RATE)
                .setScale(0, RoundingMode.HALF_UP).longValueExact();
        long deenWallet = amount.multiply(COMPONENT_RATE)
                .setScale(0, RoundingMode.HALF_UP).longValueExact();
        long monimeWithdrawal = amount.multiply(COMPONENT_RATE)
                .setScale(0, RoundingMode.HALF_UP).longValueExact();

        long totalFee = monimeDeposit + deenWallet + monimeWithdrawal;
        long totalCharged = amountValue + totalFee;

        return new ConversionFee(
                amountValue,
                totalFee,
                monimeDeposit,
                deenWallet,
                monimeWithdrawal,
                totalCharged
        );
    }
}
