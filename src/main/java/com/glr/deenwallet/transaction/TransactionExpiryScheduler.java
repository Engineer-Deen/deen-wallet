package com.glr.deenwallet.transaction;

import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Runs every minute and marks transactions still in AWAITING_PAYMENT after the payment code's
 * window (about 10 minutes) as FAILED, so an unpaid transaction does not wait forever.
 */
@Component
@RequiredArgsConstructor
public class TransactionExpiryScheduler {

    private final TransactionService transactionService;

    @Scheduled(fixedRate = 60_000)
    public void expireStaleTransactions() {
        transactionService.expireStalePendingTransactions();
    }
}
