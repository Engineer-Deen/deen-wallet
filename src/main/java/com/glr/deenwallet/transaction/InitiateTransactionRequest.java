package com.glr.deenwallet.transaction;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Pattern;
import lombok.Getter;
import lombok.Setter;

import java.math.BigDecimal;
import java.util.UUID;

/** Request body to start a transfer between two mobile-money numbers. Amount is in major units (SLE) with up to 2 decimals. */
@Getter
@Setter
public class InitiateTransactionRequest {

    // Only the minimum and decimal places are checked here. Any per-transaction or
    // daily limit is enforced elsewhere.
    @NotNull(message = "Amount is required")
    @DecimalMin(value = "1.00", message = "Amount must be at least 1.00")
    @Digits(integer = 12, fraction = 2, message = "Amount must have at most 2 decimal places")
    private BigDecimal amount;

    /** Not sent by the app: the server sets these (the paying number is only known once the code is paid). */
    private String sourceProviderId;

    private String sourcePhone;

    @NotBlank(message = "Destination provider is required")
    @Pattern(regexp = "m17|m18", message = "Only Orange Money or Africell is supported as the destination provider")
    private String destinationProviderId;

    @NotBlank(message = "Destination phone number is required")
    @Pattern(regexp = "^\\+232\\d{8}$", message = "Phone must be in format +232XXXXXXXX")
    private String destinationPhone;

    /**
     * Optional. If the destination was picked from a saved recipient,
     * the transaction links back to it so the app can show the recipient's
     * name instead of a bare number.
     */
    private UUID recipientId;
}
