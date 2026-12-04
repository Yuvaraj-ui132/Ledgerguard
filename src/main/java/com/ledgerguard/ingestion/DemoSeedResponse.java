package com.ledgerguard.ingestion;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Result of seeding deterministic demo accounts, payments, and a sample reconciliation CSV.
 */
public record DemoSeedResponse(
        boolean alreadySeeded,
        Map<String, UUID> accounts,
        List<String> seededPaymentRefs,
        String sampleRazorpayCsv
) {
}
