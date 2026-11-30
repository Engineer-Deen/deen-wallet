package com.glr.deenwallet.userwallet;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.UUID;

/** A customer's DeenWallet balance. Changed only by the guarded UPDATE queries in UserWalletRepository, never by setters. */
@Entity
@Table(name = "customer_wallets")
@Getter
@NoArgsConstructor
public class UserWallet {

    @Id
    @Column(name = "user_id", nullable = false, updatable = false)
    private UUID userId;

    @Column(name = "balance_minor", nullable = false, insertable = false, updatable = false)
    private long balanceMinor;

    @Column(name = "first_topup_at", insertable = false, updatable = false)
    private Instant firstTopupAt;

    @Column(name = "created_at", insertable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", insertable = false, updatable = false)
    private Instant updatedAt;
}
