package com.glr.deenwallet.pawapay;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.glr.deenwallet.remit.RemittanceProvider;
import com.glr.deenwallet.remit.RemittanceRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.Set;
import java.util.UUID;

/** pawaPay as the remittance processor. Everything pawaPay-specific for agents' Send abroad lives in this class. */
@Slf4j
@Component
@RequiredArgsConstructor
public class PawaPayRemittanceProvider implements RemittanceProvider {

    /** pawaPay answers that mean "not now" (our setup or their network), not "this transfer is wrong". */
    private static final Set<String> RETRY_LATER = Set.of(
            "PAWAPAY_WALLET_OUT_OF_FUNDS", "PROVIDER_TEMPORARILY_UNAVAILABLE", "UNKNOWN_ERROR",
            "NO_AUTHENTICATION", "AUTHENTICATION_ERROR", "AUTHORISATION_ERROR", "HTTP_SIGNATURE_ERROR");

    private final PawaPayClient client;
    private final PawaPayProperties props;
    private final CrossBorderAvailability availability;
    private final CrossBorderCapacity capacity;
    private final CrossBorderCorridorRepository corridors;
    private final ObjectMapper mapper = new ObjectMapper();

    @Override
    public String id() {
        return "pawapay";
    }

    @Override
    public boolean enabled() {
        return props.enabled();
    }

    @Override
    public boolean canPay(String country, String destProvider) {
        return !CrossBorderAvailability.blocks(availability.remittance(destProvider));
    }

    @Override
    public void ensureCapacity(String country, String destProvider, String currency, BigDecimal receiveAmount) {
        corridors.findByCountryAndProvider(country, destProvider).ifPresent(c -> capacity.ensure(c, receiveAmount));
    }

    @Override
    public Result send(RemittanceRequest r) {
        PawaPayResponse res;
        try {
            res = client.initiateRemittance(body(r));
        } catch (PawaPayUnavailableException e) {
            return Result.of(Outcome.UNKNOWN);
        }
        if (res.accepted()) return Result.of(Outcome.ACCEPTED);
        Outcome o = res.http() == 401 || res.http() == 403 || RETRY_LATER.contains(res.failureCode()) ? Outcome.RETRY_LATER : Outcome.FAILED;
        if ("PAWAPAY_WALLET_OUT_OF_FUNDS".equals(res.failureCode())) {
            log.error("pawaPay wallet has no money for agent transfer {} ({} {}): top up the wallet", r.reference(), r.receiveAmount(), r.receiveCurrency());
        }
        return new Result(o, null, res.failureCode().isBlank() ? "REJECTED" : res.failureCode(), res.failureMessage());
    }

    @Override
    public Result check(UUID reference) {
        PawaPayResponse res;
        try {
            res = client.checkRemittance(reference);
        } catch (PawaPayUnavailableException e) {
            return Result.of(Outcome.UNKNOWN);
        }
        if (res.notFound()) return Result.of(Outcome.NOT_FOUND);
        if (!res.found()) return Result.of(Outcome.UNKNOWN);
        String txn = res.data().path("providerTransactionId").asText(null);
        return switch (res.dataStatus()) {
            case "COMPLETED" -> new Result(Outcome.COMPLETED, txn, "", "");
            case "FAILED" -> new Result(Outcome.FAILED, txn, res.failureCode().isBlank() ? "REMITTANCE_FAILED" : res.failureCode(), res.failureMessage());
            default -> Result.of(Outcome.PENDING);   // includes IN_RECONCILIATION: wait, never refund on the clock alone
        };
    }

    /** pawaPay's remittance request. */
    private ObjectNode body(RemittanceRequest r) {
        ObjectNode b = mapper.createObjectNode();
        b.put("remittanceId", r.reference().toString());
        b.put("amount", CrossBorderTransferService.amount(r.receiveAmount()));
        b.put("currency", r.receiveCurrency());
        b.put("customerMessage", "DeenWallet Transfer");
        ObjectNode rec = b.putObject("recipient");
        rec.put("type", "MMO");
        ObjectNode acc = rec.putObject("accountDetails");
        acc.put("provider", r.destProvider());
        acc.put("phoneNumber", r.recipientPhone());
        ObjectNode rd = rec.putObject("recipientDetails");
        rd.put("firstName", r.recipientFirstName());
        rd.put("lastName", r.recipientLastName());
        ObjectNode sender = b.putObject("sender");
        ObjectNode td = sender.putObject("transactionDetails");
        td.put("transactionReference", r.reference().toString());
        td.put("originalAmount", CrossBorderTransferService.amount(r.sendAmount()));
        td.put("originalCurrency", r.sendCurrency());
        td.put("buyFxRate", r.fxRate().stripTrailingZeros().toPlainString());
        td.put("senderFees", CrossBorderTransferService.amount(r.senderFee()));
        td.put("purposeOfFunds", r.sender().purposeOfFunds());
        td.put("sourceOfFunds", r.sender().sourceOfFunds());
        ObjectNode sd = sender.putObject("senderDetails");
        sd.put("firstName", r.sender().firstName());
        sd.put("lastName", r.sender().lastName());
        sd.put("nationality", r.sender().nationality());
        sd.put("phoneNumber", r.sender().phone());
        ObjectNode addr = sd.putObject("address");
        addr.put("addressLine", r.sender().addressLine());
        addr.put("postalCode", r.sender().postalCode());
        addr.put("city", r.sender().city());
        addr.put("country", r.sender().country());
        ObjectNode id = sd.putObject("identification");
        id.put("type", r.sender().idType());
        id.put("number", r.sender().idNumber());
        return b;
    }
}
