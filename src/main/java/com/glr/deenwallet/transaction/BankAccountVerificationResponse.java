package com.glr.deenwallet.transaction;

/** Result of checking a bank account before a payout. The verification token is returned only when the check succeeds. */
public record BankAccountVerificationResponse(
        boolean verified,
        boolean verificationSupported,
        String providerId,
        String bankName,
        String accountNumber,
        String holderName,
        String message,
        String verificationToken
) {
}
