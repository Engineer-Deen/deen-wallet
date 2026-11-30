package com.glr.deenwallet.kyc;

/**
 * Thrown when a customer asks to convert more than their daily limit allows. It extends
 * IllegalArgumentException so GlobalExceptionHandler answers with HTTP 400 and the message. It must not
 * produce 401 or 403, because the app treats those as an expired session.
 */
public class KycLimitExceededException extends IllegalArgumentException {
    public KycLimitExceededException(String message) { super(message); }
}
