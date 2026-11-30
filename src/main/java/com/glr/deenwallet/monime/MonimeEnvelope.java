package com.glr.deenwallet.monime;

import java.util.List;

/**
 * The envelope that wraps every Monime API response. T is the endpoint-specific payload
 * in "result", for example a PaymentCodeResult or PayoutResult.
 */
public record MonimeEnvelope<T>(
        boolean success,
        List<String> messages,
        T result
) {
}
