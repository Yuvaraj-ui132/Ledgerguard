package com.ledgerguard.audit;

/**
 * Combined real-time ledger trial-balance and cryptographic audit-chain integrity summary.
 */
public record AuditSummaryResponse(
        long totalAccounts,
        long totalAssetBalancePaise,
        long totalLiabilityBalancePaise,
        long totalRevenueBalancePaise,
        long totalExpenseBalancePaise,
        long totalEquityBalancePaise,
        long totalClearingBalancePaise,
        boolean accountingEquationBalanced,
        long totalChainEvents,
        boolean chainIntegrityValid
) {
}
