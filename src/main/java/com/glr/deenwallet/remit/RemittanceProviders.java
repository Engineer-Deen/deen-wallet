package com.glr.deenwallet.remit;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;

/** Picks the processor in use: the one whose id() equals REMITTANCE_PROVIDER (default "pawapay"). */
@Component
public class RemittanceProviders {

    private final List<RemittanceProvider> all;
    private final String active;

    public RemittanceProviders(List<RemittanceProvider> all, @Value("${REMITTANCE_PROVIDER:pawapay}") String active) {
        this.all = all;
        this.active = active == null ? "pawapay" : active.trim().toLowerCase();
    }

    /** The processor used for new transfers. */
    public RemittanceProvider active() {
        return byId(active).orElseThrow(() -> new IllegalStateException("The payment processor '" + active + "' is not installed."));
    }

    /** The processor a transfer was started with, so changing REMITTANCE_PROVIDER never strands a transfer in progress. */
    public Optional<RemittanceProvider> byId(String id) {
        return all.stream().filter(p -> p.id().equalsIgnoreCase(id)).findFirst();
    }
}
