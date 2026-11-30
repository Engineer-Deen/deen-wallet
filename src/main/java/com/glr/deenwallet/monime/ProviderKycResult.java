package com.glr.deenwallet.monime;

/** Account holder and provider details returned by Monime when a mobile-money account is checked (KYC lookup). */
public record ProviderKycResult(
        Account account,
        Provider provider
) {
    public record Account(String id, String name, String holderName) {
    }

    public record Provider(String id, String type, String name) {
    }
}
