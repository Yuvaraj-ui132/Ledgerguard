package com.ledgerguard.audit;

/**
 * Aggregated ledger account balances for real-time trial-balance verification.
 */
public record TrialBalanceSnapshot(
        long totalAccounts,
        long totalAssetBalancePaise,
        long totalLiabilityBalancePaise,
        long totalRevenueBalancePaise,
        long totalExpenseBalancePaise,
        long totalEquityBalancePaise,
        long totalClearingBalancePaise
) {
}
