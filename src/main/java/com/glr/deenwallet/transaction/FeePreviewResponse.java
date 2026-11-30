package com.glr.deenwallet.transaction;

import java.math.BigDecimal;

/**
 * Fee preview shown to the customer before a transfer. Amounts are in SLE (major units).
 * Like TransactionResponse, it does not expose the internal fee breakdown
 * (Monime deposit fee, DeenWallet fee, Monime withdrawal fee).
 */
public record FeePreviewResponse(
        BigDecimal amount,
        BigDecimal fee,
        BigDecimal totalCharged
) {
}
