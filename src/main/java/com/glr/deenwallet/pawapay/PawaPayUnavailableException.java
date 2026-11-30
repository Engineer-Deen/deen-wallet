package com.glr.deenwallet.pawapay;

/** The outcome of a pawaPay call is unknown (timeout, network error, HTTP 5xx). It must not be treated as a failure; the status is checked later. */
public class PawaPayUnavailableException extends RuntimeException {
    public PawaPayUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
