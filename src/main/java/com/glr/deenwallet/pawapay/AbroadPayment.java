package com.glr.deenwallet.pawapay;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/** One payment made by someone abroad to a customer's Receive from Abroad link. */
@Entity
@Table(name = "abroad_payments")
@Getter
@Setter
@NoArgsConstructor
public class AbroadPayment {
    public static final String PENDING = "PENDING";
    public static final String COMPLETED = "COMPLETED";
    public static final String FAILED = "FAILED";
    public static final String REVIEW = "REVIEW";

    @Id
    private UUID id;
    @Column(name = "link_id", nullable = false)
    private UUID linkId;
    @Column(name = "user_id", nullable = false)
    private UUID userId;
    @Column(nullable = false, length = 16)
    private String status;
    @Column(name = "send_amount", nullable = false, precision = 20, scale = 2)
    private BigDecimal sendAmount;
    @Column(name = "send_currency", nullable = false, length = 3)
    private String sendCurrency;
    @Column(nullable = false, precision = 24, scale = 8)
    private BigDecimal rate;
    @Column(name = "receive_minor", nullable = false)
    private long receiveMinor;
    @Column(nullable = false, length = 3)
    private String country;
    @Column(nullable = false, length = 40)
    private String provider;
    @Column(name = "auth_type", length = 20)
    private String authType;
    @Column(name = "payer_phone", nullable = false, length = 24)
    private String payerPhone;
    @Column(name = "sender_name", nullable = false, length = 80)
    private String senderName;
    @Column(name = "sender_email", length = 120)
    private String senderEmail;
    @Column(length = 200)
    private String reason;
    @Column(name = "deposit_id", nullable = false, unique = true)
    private UUID depositId;
    @Column(name = "deposit_status", length = 24)
    private String depositStatus;
    @Column(name = "provider_txn_id", length = 100)
    private String providerTxnId;
    @Column(name = "auth_url", columnDefinition = "text")
    private String authUrl;
    @Column(name = "failure_code", length = 64)
    private String failureCode;
    @Column(name = "failure_message", length = 500)
    private String failureMessage;
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;
    @Column(name = "completed_at")
    private Instant completedAt;

    @PrePersist
    void onCreate() {
        Instant now = Instant.now();
        if (createdAt == null) createdAt = now;
        updatedAt = now;
    }

    @PreUpdate
    void onUpdate() {
        updatedAt = Instant.now();
    }
}
