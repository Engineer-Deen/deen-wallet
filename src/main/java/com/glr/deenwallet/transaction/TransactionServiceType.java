package com.glr.deenwallet.transaction;

/** The kind of service a transaction pays for. */
public enum TransactionServiceType {
    MOBILE_MONEY,
    BANK_TRANSFER,
    WAEC_RESULT_PIN,
    /** A payment link that pays into the link owner's DeenWallet balance (no payout: the balance is credited). */
    WALLET_RECEIVE
}
