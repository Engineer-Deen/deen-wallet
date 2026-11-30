package com.glr.deenwallet.userwallet;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.UUID;

/** One movement on a DeenWallet balance. Status changes only through the guarded UPDATE queries in WalletEntryRepository. */
@Entity
@Table(name = "customer_wallet_entries")
@Getter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class WalletEntry {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "user_id", nullable = false, updatable = false)
    private UUID userId;

    @Column(name = "kind", nullable = false, length = 20, updatable = false)
    private String kind;

    @Column(name = "status", nullable = false, length = 20)
    private String status;

    @Column(name = "method", length = 10, updatable = false)
    private String method;

    /** Amounts are in minor units (100 = SLE 1.00). */
    @Column(name = "amount_minor", nullable = false, updatable = false)
    private long amountMinor;

    @Column(name = "fee_minor", nullable = false, updatable = false)
    private long feeMinor;

    @Column(name = "reference", nullable = false, length = 64, updatable = false)
    private String reference;

    @Column(name = "checkout_session_id", length = 100)
    private String checkoutSessionId;

    /** Mobile money only: the provider's payment code, the USSD code the customer dials, and the number that pays. */
    @Column(name = "payment_code_id", length = 100)
    private String paymentCodeId;

    @Column(name = "ussd_code", length = 60)
    private String ussdCode;

    @Column(name = "note", length = 200)
    private String note;

    @Column(name = "created_at", nullable = false, updatable = false)
    @Builder.Default
    private Instant createdAt = Instant.now();

    @Column(name = "completed_at")
    private Instant completedAt;
}
