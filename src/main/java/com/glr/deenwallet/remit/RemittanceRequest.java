package com.glr.deenwallet.remit;

import java.math.BigDecimal;
import java.util.UUID;

/** Everything a processor needs to pay one recipient abroad. Amounts: send* in Sierra Leone leones, receive* in the recipient's currency. */
public record RemittanceRequest(UUID reference,
                                BigDecimal receiveAmount, String receiveCurrency,
                                String destCountry, String destProvider, String recipientPhone,
                                String recipientFirstName, String recipientLastName,
                                BigDecimal sendAmount, String sendCurrency, BigDecimal fxRate, BigDecimal senderFee,
                                Sender sender) {

    /** The customer who handed the money over (checked by the agent), as most processors must report them. */
    public record Sender(String firstName, String lastName, String nationality, String phone,
                         String addressLine, String postalCode, String city, String country,
                         String idType, String idNumber, String purposeOfFunds, String sourceOfFunds) { }
}
