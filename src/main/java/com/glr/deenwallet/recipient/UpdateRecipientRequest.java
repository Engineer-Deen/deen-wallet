package com.glr.deenwallet.recipient;

import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.Setter;

/** Body of the request that edits a saved recipient. Every field is optional; only the fields sent are changed. */
@Getter
@Setter
public class UpdateRecipientRequest {

    /** Optional label. Null or empty is allowed. */
    @Size(max = 50, message = "Label must be at most 50 characters")
    @Pattern(regexp = "^[^<>]*$", message = "Label cannot contain '<' or '>'")
    private String label;

    /** Optional new phone number. Changing it triggers a new provider validation. */
    private String phoneNumber;

    /** Optional. Used together with phoneNumber to validate the provider. */
    private String providerId;

    /** Optional. Used together with phoneNumber to update the holder name. */
    @Size(max = 100, message = "Holder name must be at most 100 characters")
    @Pattern(regexp = "^[^<>]*$", message = "Holder name cannot contain '<' or '>'")
    private String holderName;
}
