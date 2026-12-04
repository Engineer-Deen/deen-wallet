package com.glr.deenwallet.pawapay;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/** One manual movement of money into the Monime wallet account, written by an admin so every move is tracked. */
@Entity
@Table(name = "abroad_fund_moves")
@Getter
@Setter
@NoArgsConstructor
public class AbroadFundMove {
    @Id
    private UUID id;
    @Column(name = "amount_minor", nullable = false)
    private long amountMinor;
    @Column(name = "source_currency", length = 3)
    private String sourceCurrency;
    @Column(name = "source_amount", precision = 20, scale = 2)
    private BigDecimal sourceAmount;
    @Column(length = 120)
    private String reference;
    @Column(length = 300)
    private String note;
    @Column(name = "created_by", nullable = false)
    private UUID createdBy;
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @PrePersist
    void onCreate() {
        if (createdAt == null) createdAt = Instant.now();
    }
}
