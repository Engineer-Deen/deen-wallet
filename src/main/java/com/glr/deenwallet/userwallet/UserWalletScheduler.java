package com.glr.deenwallet.userwallet;

import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Background jobs for the DeenWallet balance: sends waiting fees and pin money out, and catches up top-ups whose payment confirmation (webhook) never arrived. */
@Component
@RequiredArgsConstructor
public class UserWalletScheduler {

    private final UserWalletService service;

    private final WalletSweepService sweeps;

    /** Sends the fees and pin money waiting to leave the wallet account, and checks the ones Monime has not confirmed. */
    @Scheduled(fixedDelay = 15_000, initialDelay = 30_000)
    public void sweep() {
        try {
            sweeps.tick();
        } catch (RuntimeException e) {
            org.slf4j.LoggerFactory.getLogger(UserWalletScheduler.class).warn("Wallet sweep tick failed: {}", e.toString());
        }
    }

    @Scheduled(fixedRate = 300_000, initialDelay = 120_000)
    public void reconcile() {
        service.reconcilePending();
    }
}
