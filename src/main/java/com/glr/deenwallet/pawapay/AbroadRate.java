package com.glr.deenwallet.pawapay;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.math.BigDecimal;
import java.time.Instant;

/** SLE per 1 unit of a currency: the market rate from the feed, the margin kept by DeenWallet Transfer, and an optional admin override. */
@Entity
@Table(name = "abroad_rates")
@Getter
@Setter
@NoArgsConstructor
public class AbroadRate {
    @Id
    @Column(length = 3)
    private String currency;
    @Column(name = "market_rate", precision = 24, scale = 8)
    private BigDecimal marketRate;
    @Column(name = "margin_percent", precision = 6, scale = 3)
    private BigDecimal marginPercent;
    @Column(name = "override_rate", precision = 24, scale = 8)
    private BigDecimal overrideRate;
    @Column(name = "fetched_at")
    private Instant fetchedAt;
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt = Instant.now();
}
