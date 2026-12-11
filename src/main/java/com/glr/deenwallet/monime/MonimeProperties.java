package com.glr.deenwallet.monime;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** Monime settings from app.monime.*: API access, webhook secret and the financial accounts money is settled into. */
@ConfigurationProperties(prefix = "app.monime")
public record MonimeProperties(
        String baseUrl,
        String accessToken,
        String spaceId,
        String webhookSecret,
        String defaultFinancialAccountId,
        /** Separate Monime financial account that receives WAEC pin payments. Optional: if empty, everything stays in the main account. */
        String waecFinancialAccountId,
        /** Optional ISO time (e.g. 2026-11-13T09:00:00Z). WAEC orders created before it were paid into the main account, so their refunds still come from the main account. */
        String waecAccountSince,
        /** Separate Monime financial account that receives customers' DeenWallet top-ups (card and bank). Required for adding money to DeenWallet. */
        String walletFinancialAccountId,
        /** Separate Monime financial account for DeenWallet Agents (their balances and withdrawals). Optional: agents cannot withdraw until it is set. */
        String agentFinancialAccountId
) {
}
