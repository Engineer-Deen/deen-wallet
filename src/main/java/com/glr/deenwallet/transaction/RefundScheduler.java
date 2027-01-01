package com.glr.deenwallet.transaction;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;

/**
 * Pays back money that was collected but could not be delivered. Safe to run repeatedly:
 * the refund uses a fixed idempotency key (refund-{transactionId}), so retries never double-refund.
 * Note: this runs on every app instance, so running more than one instance would need a scheduler lock such as ShedLock.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RefundScheduler {
    private final TransactionRepository transactionRepository;
    private final TransactionService transactionService;

    /** A failed payout that was paid from the DeenWallet balance goes back to the balance by itself (also catches any the instant refund missed). */
    @Scheduled(fixedDelay = 60_000, initialDelay = 45_000)
    public void refundFailedWalletPayouts() {
        transactionRepository.findWalletFundedByStatus(TransactionStatus.PAYOUT_FAILED, PageRequest.of(0, 50))
                .forEach(t -> {
                    try {
                        transactionService.autoRefundWalletPayout(t.getId(), true);
                    } catch (Exception e) {
                        log.warn("Automatic wallet refund for {} will be retried: {}", t.getTransactionCode(), e.toString());
                    }
                });
    }

    /** A mobile-money transfer whose payout failed goes back to the customer's DeenWallet balance by itself (Monime is asked first, so a payout that really went through is never refunded). */
    @Scheduled(fixedDelay = 60_000, initialDelay = 50_000)
    public void refundFailedTransfersToWallet() {
        transactionRepository.findMarkedForWalletRefund(TransactionStatus.PAYOUT_FAILED, PageRequest.of(0, 50))
                .forEach(t -> {
                    try {
                        transactionService.autoRefundWalletPayout(t.getId(), true);
                    } catch (Exception e) {
                        log.warn("Automatic refund of {} to the DeenWallet balance will be retried: {}", t.getTransactionCode(), e.toString());
                    }
                });
    }

    @Scheduled(fixedDelay = 60_000, initialDelay = 30_000)
    public void processPendingRefunds() {
        transactionRepository.findByStatusAndCreatedAtBefore(
                        TransactionStatus.REFUND_PENDING, Instant.now(), PageRequest.of(0, 50))
                .forEach(t -> {
                    try {
                        transactionService.processRefund(t.getId());
                    } catch (Exception e) {
                        log.error("Refund processing error for transaction {}", t.getTransactionCode(), e);
                    }
                });
    }
}
