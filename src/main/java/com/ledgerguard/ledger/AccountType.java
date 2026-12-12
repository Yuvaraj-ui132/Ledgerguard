package com.ledgerguard.ledger;

/**
 * Standard double-entry ledger account classifications.
 */
public enum AccountType {
    ASSET(true),
    EXPENSE(true),
    LIABILITY(false),
    EQUITY(false),
    REVENUE(false),
    CLEARING(false);

    private final boolean debitNormal;

    AccountType(boolean debitNormal) {
        this.debitNormal = debitNormal;
    }

    /**
     * Returns {@code true} for debit-normal accounts (ASSET, EXPENSE), {@code false} for credit-normal accounts.
     */
    public boolean isDebitNormal() {
        return debitNormal;
    }
}
