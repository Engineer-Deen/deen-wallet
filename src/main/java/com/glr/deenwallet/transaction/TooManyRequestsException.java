package com.glr.deenwallet.transaction;

/** Thrown when a client sends too many requests. GlobalExceptionHandler maps it to HTTP 429. */
public class TooManyRequestsException extends RuntimeException {
    public TooManyRequestsException(String message) { super(message); }
}
