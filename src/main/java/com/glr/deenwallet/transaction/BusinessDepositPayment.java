package com.glr.deenwallet.transaction;

import java.util.UUID;

/** Everything needed to start one customer payment for a partner deposit. Plain data, built by PaymentRequestService. */
public record BusinessDepositPayment(
        UUID businessUserId,
        UUID requestId,
        long amountMinor,
        /** What the customer pays on top, in minor units, worked out and saved when the deposit was made. */
        long customerFeeMinor,
        /** The part of the fees that is DeenWallet's own revenue now (swept to the main account). The rest is kept as the withdrawal reserve. */
        long dwOwnFeeMinor,
        /** What the card provider keeps out of the money collected (card payments only, otherwise 0). */
        long monimeFeeMinor,
        String businessName,
        String payerPhone,
        String payerName
) {
}
