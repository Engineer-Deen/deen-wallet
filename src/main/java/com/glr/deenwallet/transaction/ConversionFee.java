package com.glr.deenwallet.transaction;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * DeenWallet's conversion fee (3% by default; a super admin can change it in Fees & Limits), split into three parts: the Monime deposit fee, DeenWallet's own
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

    private static BigDecimal rate(String key) {
        return com.glr.deenwallet.settings.PlatformSettings.fraction(key);
    }

    private static long part(long amountValue, BigDecimal rate) {
        return BigDecimal.valueOf(amountValue).multiply(rate).setScale(0, RoundingMode.HALF_UP).longValueExact();
    }

    /** The total transfer fee in percent (the three parts added). Shown to customers by the withdrawal screens. */
    public static BigDecimal totalPercent() {
        return com.glr.deenwallet.settings.PlatformSettings.get(com.glr.deenwallet.settings.PlatformSettings.TRANSFER_COLLECT)
                .add(com.glr.deenwallet.settings.PlatformSettings.get(com.glr.deenwallet.settings.PlatformSettings.TRANSFER_OWN))
                .add(com.glr.deenwallet.settings.PlatformSettings.get(com.glr.deenwallet.settings.PlatformSettings.TRANSFER_PAYOUT));
    }

    /**
     * A payment link paid with USSD or mobile money pays two parts of the link size (by default 1% each, 2% in total): the collection part and,
     * when the money goes to a phone or bank, the payout part. When it goes into a DeenWallet balance, the second part is
     * DeenWallet's own revenue.
     * A card payment on a link pays the full transfer fee ({@link #calculate(long)}).
     */
    public static ConversionFee linkMobile(long amountValue, boolean toWallet) {
        long part = part(amountValue, rate(com.glr.deenwallet.settings.PlatformSettings.LINK_PART));
        long fee = part * 2;
        return new ConversionFee(amountValue, fee, part, toWallet ? part : 0L, toWallet ? 0L : part, amountValue + fee);
    }

    public static ConversionFee calculate(long amountValue) {
        long monimeDeposit = part(amountValue, rate(com.glr.deenwallet.settings.PlatformSettings.TRANSFER_COLLECT));
        long deenWallet = part(amountValue, rate(com.glr.deenwallet.settings.PlatformSettings.TRANSFER_OWN));
        long monimeWithdrawal = part(amountValue, rate(com.glr.deenwallet.settings.PlatformSettings.TRANSFER_PAYOUT));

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
