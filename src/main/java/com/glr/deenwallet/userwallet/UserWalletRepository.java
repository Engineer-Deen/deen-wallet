package com.glr.deenwallet.userwallet;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.UUID;

/** Atomic balance changes for the DeenWallet balance. Amounts are in minor units (100 = SLE 1.00). */
public interface UserWalletRepository extends JpaRepository<UserWallet, UUID> {

    /** Creates the balance row on first use. Safe to repeat. */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = "INSERT INTO customer_wallets (user_id, balance_minor, created_at, updated_at) VALUES (:uid, 0, now(), now()) "
            + "ON CONFLICT (user_id) DO NOTHING", nativeQuery = true)
    int ensure(@Param("uid") UUID uid);

    /** Adds money. One atomic statement, so concurrent credits can never overwrite each other. */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = "UPDATE customer_wallets SET balance_minor = balance_minor + :amt, "
            + "first_topup_at = COALESCE(first_topup_at, now()), updated_at = now() WHERE user_id = :uid", nativeQuery = true)
    int credit(@Param("uid") UUID uid, @Param("amt") long amt);

    /** Takes money only when the balance covers it (one atomic statement): returns 0 when it does not, and the balance never goes below zero. */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = "UPDATE customer_wallets SET balance_minor = balance_minor - :amt, updated_at = now() "
            + "WHERE user_id = :uid AND balance_minor >= :amt", nativeQuery = true)
    int debit(@Param("uid") UUID uid, @Param("amt") long amt);
}
