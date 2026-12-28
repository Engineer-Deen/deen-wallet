package com.glr.deenwallet.transaction;

/** The kind of service a transaction pays for. */
public enum TransactionServiceType {
    MOBILE_MONEY,
    BANK_TRANSFER,
    WAEC_RESULT_PIN,
    /** A payment link that pays into the link owner's DeenWallet balance (no payout: the balance is credited). */
    WALLET_RECEIVE,
    /** A partner's deposit (Partner API): the customer pays, the business wallet is credited after the partner fee. Not counted in anyone's KYC limit. */
    BUSINESS_DEPOSIT
}
