package com.glr.deenwallet.monime;

/**
 * What Monime returns for a payment code. Checkout sessions are also reported in this shape
 * (see MonimeClient.getPaymentCode) so that later steps handle both the same way.
 * The name of the USSD code field (ussdCode) is not confirmed against Monime's response schema.
 * TODO: Confirm it with a real test call.
 */
public record PaymentCodeResult(
        String id,
        String status,
        String mode,
        String name,
        Money amount,
        String ussdCode,
        String reference,
        String financialAccountId,
        String createTime,
        String updateTime
) {
}
