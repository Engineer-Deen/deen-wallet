package com.glr.deenwallet.pawapay;

import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface AbroadPaymentRepository extends JpaRepository<AbroadPayment, UUID> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT p FROM AbroadPayment p WHERE p.id = :id")
    Optional<AbroadPayment> findByIdForUpdate(@Param("id") UUID id);

    Optional<AbroadPayment> findByDepositId(UUID depositId);

    List<AbroadPayment> findByUserIdOrderByCreatedAtDesc(UUID userId, Pageable page);

    List<AbroadPayment> findAllByOrderByCreatedAtDesc(Pageable page);

    long countByStatus(String status);

    long countByLinkIdAndCreatedAtAfter(UUID linkId, Instant after);

    long countByPayerPhoneAndStatusAndCreatedAtAfter(String payerPhone, String status, Instant after);

    /** Open payments not checked for a little while, oldest first. Very old ones are left alone here (an admin sees them as Pending). */
    @Query("SELECT p FROM AbroadPayment p WHERE p.status = 'PENDING' AND p.createdAt > :notBefore AND p.updatedAt < :checkedBefore ORDER BY p.updatedAt")
    List<AbroadPayment> findOpen(@Param("notBefore") Instant notBefore, @Param("checkedBefore") Instant checkedBefore, Pageable page);

    /** What a customer has received through the link since a time, in minor units of SLE. */
    @Query("SELECT COALESCE(SUM(p.receiveMinor), 0) FROM AbroadPayment p WHERE p.userId = :uid AND p.status = 'COMPLETED' AND p.completedAt >= :since")
    long receivedSince(@Param("uid") UUID userId, @Param("since") Instant since);

    /** What a customer has received or is about to receive (payments still waiting count, so two quick payments cannot jump a limit). */
    @Query("SELECT COALESCE(SUM(p.receiveMinor), 0) FROM AbroadPayment p WHERE p.userId = :uid AND p.status IN ('COMPLETED', 'PENDING') AND p.createdAt >= :since")
    long committedSince(@Param("uid") UUID userId, @Param("since") Instant since);

    /** Completed payments per currency: [currency, count, amount paid in that currency, SLE credited in minor units]. */
    @Query("SELECT p.sendCurrency, COUNT(p), COALESCE(SUM(p.sendAmount), 0), COALESCE(SUM(p.receiveMinor), 0) "
            + "FROM AbroadPayment p WHERE p.status = 'COMPLETED' AND p.completedAt >= :since GROUP BY p.sendCurrency ORDER BY p.sendCurrency")
    List<Object[]> completedSince(@Param("since") Instant since);
}
