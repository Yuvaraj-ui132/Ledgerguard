package com.ledgerguard.audit;

/**
 * Result of walking and verifying the cryptographic audit hash chain.
 */
public record AuditIntegrityReport(
        boolean valid,
        long verifiedCount,
        Long firstCorruptedSequence,
        String status
) {
}
