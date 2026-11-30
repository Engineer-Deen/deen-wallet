package com.glr.deenwallet.monime;

/**
 * Money as Monime represents it: a currency code plus an integer value in the currency's minor unit.
 * For SLE, value 100 is Le 1.00, the same way cents work for USD.
 */
public record Money(String currency, long value) {
}
