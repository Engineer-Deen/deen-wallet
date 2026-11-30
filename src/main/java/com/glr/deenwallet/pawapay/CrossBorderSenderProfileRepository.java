package com.glr.deenwallet.pawapay;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

/** Stored sender details for cross-border transfers, keyed by user id. */
public interface CrossBorderSenderProfileRepository extends JpaRepository<CrossBorderSenderProfile, UUID> {
}
