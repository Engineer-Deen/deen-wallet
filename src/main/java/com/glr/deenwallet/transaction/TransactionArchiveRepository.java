package com.glr.deenwallet.transaction;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Read access to archived (moved-out) transactions, used for support tracing and a user's history. */
public interface TransactionArchiveRepository extends JpaRepository<TransactionArchive, UUID> {

    /** Support/admin tracing: finding an old transaction that is no longer in the main table. */
    Optional<TransactionArchive> findByTransactionCode(String transactionCode);

    @Query("SELECT a FROM TransactionArchive a WHERE a.userId = :userId ORDER BY a.createdAt DESC")
    List<TransactionArchive> findByUserId(@Param("userId") UUID userId, Pageable pageable);
}
