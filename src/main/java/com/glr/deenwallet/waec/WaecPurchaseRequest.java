package com.glr.deenwallet.waec;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.Setter;

/** Request body for starting a WAEC pin purchase. */
@Getter
@Setter
public class WaecPurchaseRequest {

    /** Not sent by the app: the server sets these (the paying number is only known once the code is paid). */
    private String sourceProviderId;
    private String sourcePhone;

    @NotNull(message = "Choose how many pins you want to buy")
    @Min(value = 1, message = "Choose at least 1 pin")
    @Max(value = 20, message = "Too many pins in one purchase")
    private Integer quantity;

    /** Optional. Empty means "use my registered email". */
    @Size(max = 254, message = "Email is too long")
    private String deliveryEmail;

    /** Only EMAIL is available for now; phone delivery is coming soon. */
    @Size(max = 10)
    private String deliveryChannel;
}
