package com.glr.deenwallet.transaction;

import java.util.UUID;

/** Everything needed to start one customer payment for a partner deposit. Plain data, built by PaymentRequestService. */
public record BusinessDepositPayment(
        UUID businessUserId,
        UUID requestId,
        long amountMinor,
        /** The partner's fee in minor units, already worked out and saved when the deposit was made. */
        long partnerFeeMinor,
        String businessName,
        String payerPhone,
        String payerName
) {
}
