package com.glr.deenwallet.waec;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Locale;
import java.util.regex.Pattern;

/** Price (SLE 35 by default), service charge (2% by default) and purchase rules, all set in Fees & Limits, for WAEC Result Pins. All money is in minor units (1 SLE = 100). */
@Component
public class WaecPricing {

    private static final Pattern EMAIL =
            Pattern.compile("^[A-Za-z0-9._%+\\-]{1,64}@[A-Za-z0-9.\\-]{1,190}\\.[A-Za-z]{2,24}$");

    /** The price of one pin in minor units (35.00 SLE by default). Set in Fees & Limits. */
    private static long unitPriceMinor() {
        return com.glr.deenwallet.settings.PlatformSettings.minor(com.glr.deenwallet.settings.PlatformSettings.WAEC_PRICE);
    }

    public record Quote(int quantity, long unitPriceMinor, long amountMinor, long feeMinor, long totalMinor) {}

    /** Pins allowed per purchase (5 by default, 1 to 20). Set in Fees & Limits. */
    public int maxQuantity() {
        return com.glr.deenwallet.settings.PlatformSettings.get(com.glr.deenwallet.settings.PlatformSettings.WAEC_MAX_PINS).intValueExact();
    }

    public int requireQuantity(Integer quantity) {
        if (quantity == null || quantity < 1) {
            throw new IllegalArgumentException("Choose how many pins you want to buy.");
        }
        if (quantity > maxQuantity()) {
            throw new IllegalArgumentException("You can buy at most " + maxQuantity() + " pins at a time.");
        }
        return quantity;
    }

    /** A pin bought from the DeenWallet balance costs the pin price only: no service charge. */
    public Quote walletQuote(int quantity) {
        long price = unitPriceMinor();
        long amount = Math.multiplyExact(price, (long) quantity);
        return new Quote(quantity, price, amount, 0L, amount);
    }

    /** Quote for a card or mobile-money payment: pin price plus the service charge, rounded half up to a whole minor unit. */
    public Quote quote(int quantity) {
        long price = unitPriceMinor();
        long amount = Math.multiplyExact(price, (long) quantity);
        long fee = BigDecimal.valueOf(amount).multiply(com.glr.deenwallet.settings.PlatformSettings.fraction(com.glr.deenwallet.settings.PlatformSettings.WAEC_FEE)).setScale(0, RoundingMode.HALF_UP).longValueExact();
        return new Quote(quantity, price, amount, fee, amount + fee);
    }

    /** Uses the registered email unless the customer typed another one, which must look valid. */
    public String resolveDeliveryEmail(String requested, String registeredEmail) {
        String chosen = (requested == null || requested.isBlank()) ? registeredEmail : requested;
        if (chosen == null || chosen.isBlank()) {
            throw new IllegalArgumentException("An email address is required to receive your pin.");
        }
        chosen = chosen.trim().toLowerCase(Locale.ROOT);
        if (chosen.length() > 254 || !EMAIL.matcher(chosen).matches()) {
            throw new IllegalArgumentException("Enter a valid email address.");
        }
        return chosen;
    }
}
