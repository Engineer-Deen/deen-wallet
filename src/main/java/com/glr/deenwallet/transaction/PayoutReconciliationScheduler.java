package com.glr.deenwallet.transaction;

import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

/**
 * Every 2 minutes, re-checks payouts that are still PAYING_OUT after a 2 minute grace period.
 * Stale AWAITING_PAYMENT and PAID_IN transactions, including safe payout resumption,
 * are handled by TransactionExpiryScheduler and TransactionService.
 */
@Component
@RequiredArgsConstructor
public class PayoutReconciliationScheduler {
    private static final int BATCH_SIZE = 50;

    private final TransactionRepository transactionRepository;
    private final TransactionService transactionService;

    @Scheduled(fixedRate = 120_000)
    public void reconcileStalePayouts() {
        // At most BATCH_SIZE transactions per run; the rest are picked up on the next run.
        Instant cutoff = Instant.now().minus(2, ChronoUnit.MINUTES);

        transactionRepository.findByStatusAndCreatedAtBefore(
                        TransactionStatus.PAYING_OUT, cutoff, PageRequest.of(0, BATCH_SIZE))
                .stream()
                .map(Transaction::getMonimePayoutId)
                .filter(id -> id != null && !id.isBlank())
                .forEach(transactionService::reconcilePayout);
    }
}
