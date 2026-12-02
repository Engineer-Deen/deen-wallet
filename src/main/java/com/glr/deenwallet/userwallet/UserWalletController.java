package com.glr.deenwallet.userwallet;

import com.glr.deenwallet.transaction.BankTransferRequest;
import com.glr.deenwallet.transaction.ConversionFee;
import com.glr.deenwallet.transaction.InitiateTransactionRequest;
import com.glr.deenwallet.transaction.TransactionResponse;
import com.glr.deenwallet.transaction.TransactionService;
import com.glr.deenwallet.waec.WaecPurchaseRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.RequestParam;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.util.UUID;

/** The customer's DeenWallet balance and adding money to it. */
@RestController
@RequestMapping("/api/my-wallet")
@RequiredArgsConstructor
public class UserWalletController {

    private final UserWalletService service;
    private final TransactionService transactions;

    @Value("${app.public-base-url:https://api.deenwallapp.com}")
    private String publicBaseUrl;

    public record TopupRequest(@NotBlank String method, @NotNull @DecimalMin("0.01") BigDecimal amount) { }

    @GetMapping
    public ResponseEntity<UserWalletService.Summary> summary() {
        return ResponseEntity.ok(service.summary(currentUserId()));
    }

    @PostMapping("/topup")
    public ResponseEntity<UserWalletService.Started> topup(@Valid @RequestBody TopupRequest request) {
        String base = publicBaseUrl == null ? "" : publicBaseUrl.trim().replaceAll("/+$", "");
        return ResponseEntity.ok(service.startTopup(currentUserId(), request.method(), request.amount(), base + "/wallet-return.html"));
    }

    /** All wallet activity, newest first, 30 at a time. */
    @GetMapping("/history")
    public ResponseEntity<UserWalletService.History> history(@RequestParam(defaultValue = "0") int page) {
        return ResponseEntity.ok(service.history(currentUserId(), page));
    }

    /** Opens a payment that is still waiting (the customer closed the screen before paying). */
    @GetMapping("/topup/{id}")
    public ResponseEntity<UserWalletService.Started> resume(@org.springframework.web.bind.annotation.PathVariable("id") UUID id) {
        return ResponseEntity.ok(service.resumeTopup(currentUserId(), id));
    }

    public record MobilePay(
            @NotBlank @Pattern(regexp = "m17|m18", message = "Choose Orange Money or Africell") String destinationProviderId,
            @NotBlank @Pattern(regexp = "^\\+232\\d{8}$", message = "Phone must be in format +232XXXXXXXX") String destinationPhone,
            @NotNull @DecimalMin(value = "1.00", message = "Amount must be at least 1.00") @Digits(integer = 12, fraction = 2) BigDecimal amount,
            UUID recipientId) { }

    public record BankPay(
            @NotBlank @Size(max = 64) String bankProviderId,
            @NotBlank @Size(max = 64) String bankAccountNumber,
            @NotNull @DecimalMin(value = "1.00", message = "Amount must be at least 1.00") @Digits(integer = 12, fraction = 2) BigDecimal amount,
            UUID recipientId) { }

    public record WaecPay(
            @NotNull @Min(1) @Max(20) Integer quantity,
            @Size(max = 254) String deliveryEmail) { }

    public record SpendFee(BigDecimal amount, BigDecimal fee, BigDecimal total) { }

    /** What a transfer costs when it is paid from the balance (the 1% collection part was already paid when the money was added). */
    @GetMapping("/fee")
    public ResponseEntity<SpendFee> fee(@RequestParam BigDecimal amount) {
        if (amount == null || amount.compareTo(BigDecimal.ONE) < 0 || amount.scale() > 2) {
            throw new IllegalArgumentException("Amount must be at least 1.00 SLE and have at most 2 decimal places");
        }
        long minor = amount.movePointRight(2).longValueExact();
        ConversionFee f = TransactionService.walletFeeFor(minor);
        return ResponseEntity.ok(new SpendFee(BigDecimal.valueOf(minor, 2), BigDecimal.valueOf(f.feeValue(), 2), BigDecimal.valueOf(f.totalChargedValue(), 2)));
    }

    @PostMapping("/pay/mobile-money")
    public ResponseEntity<TransactionResponse> payMobileMoney(@Valid @RequestBody MobilePay r) {
        InitiateTransactionRequest req = new InitiateTransactionRequest();
        req.setAmount(r.amount());
        req.setDestinationProviderId(r.destinationProviderId());
        req.setDestinationPhone(r.destinationPhone());
        req.setRecipientId(r.recipientId());
        return ResponseEntity.ok(transactions.initiateFromWallet(currentUserId(), req));
    }

    @PostMapping("/pay/bank")
    public ResponseEntity<TransactionResponse> payBank(@Valid @RequestBody BankPay r) {
        BankTransferRequest req = new BankTransferRequest();
        req.setAmount(r.amount());
        req.setBankProviderId(r.bankProviderId());
        req.setBankAccountNumber(r.bankAccountNumber());
        req.setRecipientId(r.recipientId());
        return ResponseEntity.ok(transactions.initiateBankTransferFromWallet(currentUserId(), req));
    }

    @PostMapping("/pay/waec")
    public ResponseEntity<TransactionResponse> payWaec(@Valid @RequestBody WaecPay r) {
        WaecPurchaseRequest req = new WaecPurchaseRequest();
        req.setQuantity(r.quantity());
        req.setDeliveryEmail(r.deliveryEmail());
        req.setDeliveryChannel("EMAIL");
        return ResponseEntity.ok(transactions.initiateWaecPurchaseFromWallet(currentUserId(), req));
    }

    public record LookupRequest(@NotBlank @Size(max = 40) String to) { }

    public record SendRequest(
            @NotBlank @Size(max = 40) String to,
            @NotNull @DecimalMin(value = "1.00", message = "Amount must be at least 1.00") @Digits(integer = 12, fraction = 2) BigDecimal amount,
            @Size(max = 60) String note) { }

    /** Who a DeenWallet number belongs to (first name and last initial), shown before sending. */
    @PostMapping("/lookup")
    public ResponseEntity<UserWalletService.TransferTarget> lookup(@Valid @RequestBody LookupRequest r) {
        return ResponseEntity.ok(service.lookupTransferRecipient(currentUserId(), r.to()));
    }

    /** Free, instant transfer to another DeenWallet customer. The app asks for the PIN before calling this. */
    @PostMapping("/send")
    public ResponseEntity<UserWalletService.Transferred> send(@Valid @RequestBody SendRequest r) {
        return ResponseEntity.ok(service.transfer(currentUserId(), r.to(), r.amount(), r.note()));
    }

    private UUID currentUserId() {
        String userId = (String) SecurityContextHolder.getContext().getAuthentication().getPrincipal();
        return UUID.fromString(userId);
    }
}
