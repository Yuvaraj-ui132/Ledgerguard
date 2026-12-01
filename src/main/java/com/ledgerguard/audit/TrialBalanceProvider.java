package com.ledgerguard.audit;

/**
 * Read-only SPI implemented by the ledger module to provide trial-balance aggregates without creating a cycle.
 */
public interface TrialBalanceProvider {

    TrialBalanceSnapshot snapshot();
}
