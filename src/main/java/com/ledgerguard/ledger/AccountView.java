package com.ledgerguard.ledger;

import java.time.Instant;
import java.util.UUID;

/**
 * Public read projection of a ledger account.
 */
public record AccountView(
        UUID id,
        String code,
        String name,
        AccountType accountType,
        String currency,
        long balancePaise,
        boolean allowOverdraft,
        Instant createdAt
) {
}
