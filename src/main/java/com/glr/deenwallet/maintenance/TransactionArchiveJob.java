package com.glr.deenwallet.maintenance;

import com.glr.deenwallet.transaction.Transaction;
import com.glr.deenwallet.transaction.TransactionArchive;
import com.glr.deenwallet.transaction.TransactionArchiveRepository;
import com.glr.deenwallet.transaction.TransactionRepository;
import com.glr.deenwallet.transaction.TransactionStatus;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

/**
 * Nightly job that moves old, finished transactions (completed, failed or canceled) from the
 * `transactions` table into `transactions_archive`. Customer history and dashboard queries then
 * scan a smaller table, while the financial record is kept.
 *
 * Rows are moved, never deleted, because transaction records normally have a legal retention
 * period (AML and audit). Confirm the required period with compliance before adding any code
 * that permanently deletes archived rows.
 *
 * Settings (environment variables, no code change needed):
 *   TRANSACTION_ARCHIVE_AFTER_DAYS (default 180): minimum age of a finished transaction before it is archived.
 *   TRANSACTION_ARCHIVE_ENABLED (default true): set to false to switch the job off.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TransactionArchiveJob {

    private static final List<TransactionStatus> FINAL_STATUSES =
            List.of(TransactionStatus.COMPLETED, TransactionStatus.FAILED, TransactionStatus.CANCELED);
    private static final int BATCH_SIZE = 500;
    private static final int MAX_BATCHES_PER_RUN = 200; // caps one run at 100k rows

    private final TransactionRepository transactionRepository;
    private final TransactionArchiveRepository transactionArchiveRepository;
    private final TransactionTemplate transactionTemplate;

    @Value("${app.transaction-archive.after-days:180}")
    private int archiveAfterDays;

    @Value("${app.transaction-archive.enabled:true}")
    private boolean enabled;

    /** Runs daily at 03:15 server time and archives in batches, stopping when a batch is not full. */
    @Scheduled(cron = "0 15 3 * * *")
    public void archiveOldTransactions() {
        if (!enabled) {
            log.info("Transaction archiving is disabled (app.transaction-archive.enabled=false)");
            return;
        }
        Instant cutoff = Instant.now().minus(archiveAfterDays, ChronoUnit.DAYS);
        int totalArchived = 0;

        for (int batch = 0; batch < MAX_BATCHES_PER_RUN; batch++) {
            int archivedThisBatch = archiveOneBatch(cutoff);
            totalArchived += archivedThisBatch;
            if (archivedThisBatch < BATCH_SIZE) {
                break; // fewer than a full batch = nothing left to archive
            }
        }
        log.info("Transaction archiving: moved {} transactions older than {} days to transactions_archive",
                totalArchived, archiveAfterDays);
    }

    /** Archives one batch in its own database transaction, so locks are never held over thousands of rows at once. */
    private int archiveOneBatch(Instant cutoff) {
        return transactionTemplate.execute(status -> {
            List<Transaction> batch = transactionRepository.findArchivable(
                    FINAL_STATUSES, cutoff, PageRequest.of(0, BATCH_SIZE));
            if (batch.isEmpty()) {
                return 0;
            }
            List<TransactionArchive> archived = batch.stream().map(TransactionArchive::from).toList();
            transactionArchiveRepository.saveAll(archived);
            transactionRepository.deleteAllInBatch(batch);
            return batch.size();
        });
    }
}
