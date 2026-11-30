package com.glr.deenwallet.transaction;

import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/**
 * Customer endpoints for starting a transfer, listing and reading one's own transactions,
 * and previewing the fee. The user is always taken from the authenticated token.
 */
@RestController
@RequestMapping("/api/transactions")
@RequiredArgsConstructor
public class TransactionController {

    private final TransactionService transactionService;

    @PostMapping
    public ResponseEntity<TransactionResponse> initiate(
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody InitiateTransactionRequest request) {
        return ResponseEntity.ok(transactionService.initiate(currentUserId(), request, idempotencyKey));
    }

    @GetMapping
    public ResponseEntity<List<TransactionResponse>> list() {
        List<Transaction> transactions = transactionService.listForUser(currentUserId());
        List<TransactionResponse> responses = transactions.stream()
                .map(TransactionResponse::from)
                .toList();
        return ResponseEntity.ok(responses);
    }

    @GetMapping("/{id}")
    public ResponseEntity<TransactionResponse> get(@PathVariable UUID id) {
        Transaction transaction = transactionService.getForUser(currentUserId(), id);
        return ResponseEntity.ok(TransactionResponse.from(transaction));
    }

    /**
     * Shows amount, fee and total charged while the customer types, before a transfer
     * is started. The amount is in SLE (major units). It uses the same
     * ConversionFee.calculate() as the real transfer, so the numbers match what
     * POST /api/transactions charges. No Monime call and nothing is saved.
     */
    @GetMapping("/preview-fee")
    public ResponseEntity<FeePreviewResponse> previewFee(@RequestParam BigDecimal amount) {
        if (amount == null
                || amount.compareTo(BigDecimal.ONE) < 0
                || amount.scale() > 2) {
            throw new IllegalArgumentException("Amount must be at least 1.00 SLE and have at most 2 decimal places");
        }
        long minorUnits = amount.movePointRight(2).longValueExact();
        ConversionFee fee = ConversionFee.calculate(minorUnits);

        return ResponseEntity.ok(new FeePreviewResponse(
                toDecimal(minorUnits),
                toDecimal(fee.feeValue()),
                toDecimal(fee.totalChargedValue())
        ));
    }

    /** Converts minor units (100 = SLE 1.00) to a decimal amount. */
    private BigDecimal toDecimal(long minorUnits) {
        return BigDecimal.valueOf(minorUnits).movePointLeft(2);
    }

    private UUID currentUserId() {
        String userId = (String) SecurityContextHolder.getContext()
                .getAuthentication()
                .getPrincipal();
        return UUID.fromString(userId);
    }
}
