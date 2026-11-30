package com.glr.deenwallet.transaction;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.Setter;

import java.math.BigDecimal;
import java.util.UUID;

/** Request body for sending money from a mobile money number to a bank account. The amount is an SLE decimal, not minor units. */
@Getter
@Setter
public class BankTransferRequest {
    private UUID recipientId;
    @NotNull(message = "Amount is required")
    @DecimalMin(value = "1.00", message = "Amount must be at least 1.00")
    @Digits(integer = 12, fraction = 2, message = "Amount must have at most 2 decimal places")
    private BigDecimal amount;

    /** Not sent by the app: the server sets these (the paying number is only known once the code is paid). */
    private String sourceProviderId;
    private String sourcePhone;

    @NotBlank(message = "Bank provider is required")
    @Size(max = 64, message = "Bank provider is invalid")
    private String bankProviderId;

    @NotBlank(message = "Bank account number is required")
    @Size(min = 1, max = 64, message = "Bank account number is invalid")
    private String bankAccountNumber;
}
