package com.glr.deenwallet.remit;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * The payment processor that pays the person abroad. To use a different processor, write one class that implements this
 * interface (see PawaPayRemittanceProvider), make it a Spring @Component with its own id(), and set REMITTANCE_PROVIDER=<that id>
 * on the server. Nothing else in DeenWallet Transfer needs to change.
 *
 * Rules every implementation must follow:
 *  - send() and check() are safe to repeat: the same reference never pays twice;
 *  - an unknown outcome (timeout, server error) is UNKNOWN, never FAILED - FAILED means the money was definitely not sent;
 *  - they never throw for a payment problem; they answer with an Outcome.
 */
public interface RemittanceProvider {

    /** Short unique name saved with every transfer, e.g. "pawapay". */
    String id();

    /** True when the processor is set up on this server (keys present). */
    boolean enabled();

    /** False when this route is closed right now. Delayed or unknown routes still return true. */
    boolean canPay(String country, String destProvider);

    /** Throws an IllegalStateException with a message for the agent when the processor cannot cover this payout; does nothing otherwise. */
    void ensureCapacity(String country, String destProvider, String currency, BigDecimal receiveAmount);

    /** Asks the processor to pay the recipient. ACCEPTED, RETRY_LATER (not now, try again), FAILED (refused) or UNKNOWN (no answer). */
    Result send(RemittanceRequest request);

    /** Reads the real status of a payment already sent. COMPLETED, FAILED, PENDING, NOT_FOUND (never received it) or UNKNOWN (no answer). */
    Result check(UUID reference);

    enum Outcome { ACCEPTED, COMPLETED, FAILED, PENDING, NOT_FOUND, RETRY_LATER, UNKNOWN }

    record Result(Outcome outcome, String providerTxnId, String failureCode, String failureMessage) {
        public static Result of(Outcome o) { return new Result(o, null, "", ""); }
    }
}
