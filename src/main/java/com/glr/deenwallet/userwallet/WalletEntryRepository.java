package com.glr.deenwallet.userwallet;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Data access for wallet entries (top-ups and similar credits to a customer's DeenWallet balance). */
public interface WalletEntryRepository extends JpaRepository<WalletEntry, UUID> {

    Optional<WalletEntry> findByCheckoutSessionId(String checkoutSessionId);

    Optional<WalletEntry> findByPaymentCodeId(String paymentCodeId);

    Optional<WalletEntry> findByReference(String reference);

    List<WalletEntry> findByUserIdOrderByCreatedAtDesc(UUID userId, Pageable pageable);

    List<WalletEntry> findByUserIdAndKindAndStatusAndCreatedAtAfterOrderByCreatedAtDesc(
            UUID userId, String kind, String status, Instant after, Pageable pageable);

    List<WalletEntry> findByKindAndStatusAndCreatedAtBeforeOrderByCreatedAtAsc(
            String kind, String status, Instant before, Pageable pageable);

    long countByUserIdAndKindAndStatusAndCreatedAtAfter(UUID userId, String kind, String status, Instant after);

    /** Money in top-ups that were started but not paid yet (so several open top-ups cannot together pass the balance maximum). */
    @Query("SELECT COALESCE(SUM(e.amountMinor), 0) FROM WalletEntry e WHERE e.userId = :u AND e.kind = :k AND e.status = :s AND e.createdAt > :after")
    long sumByUserIdAndKindAndStatusAndCreatedAtAfter(@Param("u") UUID userId, @Param("k") String kind, @Param("s") String status, @Param("after") Instant after);

    /** Card and bank top-ups (any method but the given one) that have no checkout page attached yet. */
    long countByKindAndStatusAndMethodNotAndCheckoutSessionIdIsNull(String kind, String status, String method);

    /** Top-ups by the given method that have no payment code attached yet. */
    long countByKindAndStatusAndMethodAndPaymentCodeIdIsNull(String kind, String status, String method);

    /** PENDING or FAILED to COMPLETED, once. Returns 1 only for the caller that made the change (that caller credits the balance). */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE WalletEntry e SET e.status = 'COMPLETED', e.completedAt = :now WHERE e.id = :id AND e.status <> 'COMPLETED'")
    int markCompleted(@Param("id") UUID id, @Param("now") Instant now);

    /** PENDING to FAILED (never touches a completed entry). */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE WalletEntry e SET e.status = 'FAILED', e.note = :note WHERE e.id = :id AND e.status = 'PENDING'")
    int markFailed(@Param("id") UUID id, @Param("note") String note);

    /** Links a checkout session to an entry once; returns 0 if a session is already attached. */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE WalletEntry e SET e.checkoutSessionId = :sid WHERE e.id = :id AND e.checkoutSessionId IS NULL")
    int attachSession(@Param("id") UUID id, @Param("sid") String sid);

    /** Links a mobile money payment code and its USSD code to an entry once; returns 0 if a code is already attached. */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE WalletEntry e SET e.paymentCodeId = :cid, e.ussdCode = :ussd WHERE e.id = :id AND e.paymentCodeId IS NULL")
    int attachPaymentCode(@Param("id") UUID id, @Param("cid") String cid, @Param("ussd") String ussd);
}
