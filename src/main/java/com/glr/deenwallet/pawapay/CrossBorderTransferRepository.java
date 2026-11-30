package com.glr.deenwallet.pawapay;

import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface CrossBorderTransferRepository extends JpaRepository<CrossBorderTransfer, UUID> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT t FROM CrossBorderTransfer t WHERE t.id = :id")
    Optional<CrossBorderTransfer> findByIdForUpdate(@Param("id") UUID id);

    Optional<CrossBorderTransfer> findByDepositId(UUID depositId);

    Optional<CrossBorderTransfer> findByRemittanceId(UUID remittanceId);

    Optional<CrossBorderTransfer> findByRefundId(UUID refundId);

    @Query("SELECT t FROM CrossBorderTransfer t WHERE t.status IN :open AND t.updatedAt < :before ORDER BY t.updatedAt")
    List<CrossBorderTransfer> findOpenOlderThan(@Param("open") List<CrossBorderStatus> open, @Param("before") Instant before, Pageable page);

    List<CrossBorderTransfer> findByUserIdOrderByCreatedAtDesc(UUID userId, Pageable page);

    List<CrossBorderTransfer> findAllByOrderByCreatedAtDesc(Pageable page);

    /** Transfers paid from DeenWallet balances since a time, per currency: [currency, count, SLE paid, amount sent abroad]. */
    @Query("SELECT t.receiveCurrency, COUNT(t), COALESCE(SUM(t.sendAmount + t.feeAmount), 0), COALESCE(SUM(t.receiveAmount), 0) "
            + "FROM CrossBorderTransfer t WHERE t.payerProvider = 'WALLET' AND t.status IN :statuses AND t.createdAt >= :since "
            + "GROUP BY t.receiveCurrency ORDER BY t.receiveCurrency")
    List<Object[]> walletFundedSince(@Param("since") Instant since, @Param("statuses") java.util.Collection<CrossBorderStatus> statuses);

    /** Total amount that wallet-paid transfers still in progress will take from the pawaPay wallet of a country, in that country's currency. */
    @Query("SELECT COALESCE(SUM(t.receiveAmount), 0) FROM CrossBorderTransfer t WHERE t.payerProvider = 'WALLET' "
            + "AND t.destCountry = :country AND t.receiveCurrency = :currency AND t.status IN :statuses")
    java.math.BigDecimal walletInFlight(@Param("country") String country, @Param("currency") String currency,
                              @Param("statuses") java.util.Collection<CrossBorderStatus> statuses);

    Optional<CrossBorderTransfer> findByUserIdAndClientRequestId(UUID userId, UUID clientRequestId);

    long countByUserIdAndStatusIn(UUID userId, java.util.Collection<CrossBorderStatus> statuses);
}
