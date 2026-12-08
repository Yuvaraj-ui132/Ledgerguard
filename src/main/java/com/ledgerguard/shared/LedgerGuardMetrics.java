package com.ledgerguard.shared;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Locale;

/**
 * Centralized Micrometer domain metrics collector exposed across LedgerGuard modules via Open shared kernel.
 */
@Component
public class LedgerGuardMetrics {

    private final MeterRegistry meterRegistry;

    public LedgerGuardMetrics(@Autowired(required = false) MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    public void recordJournalPosted(String entryType) {
        incrementCounter("ledgerguard.ledger.journals.posted", "type", normalizeTag(entryType));
    }

    public void recordPaymentCaptured(boolean replayed) {
        incrementCounter("ledgerguard.ingestion.payments", "outcome", replayed ? "replayed" : "created");
    }

    public void recordReconciliationBreak(String breakReason) {
        incrementCounter("ledgerguard.reconciliation.breaks", "reason", normalizeTag(breakReason));
    }

    public void recordTriageDecision(String guardrailStatus) {
        incrementCounter("ledgerguard.triage.decisions", "guardrail_status", normalizeTag(guardrailStatus));
    }

    public void recordApprovalDecision(String decision) {
        incrementCounter("ledgerguard.approvals.decisions", "decision", normalizeTag(decision));
    }

    public void recordOutboxDlqReplay() {
        if (meterRegistry == null) {
            return;
        }
        Counter.builder("ledgerguard.outbox.dlq.replays")
                .description("Total number of dead-lettered outbox events manually replayed by an administrator")
                .register(meterRegistry)
                .increment();
    }

    private void incrementCounter(String name, String tagKey, String tagValue) {
        if (meterRegistry == null) {
            return;
        }
        Counter.builder(name)
                .tag(tagKey, tagValue)
                .register(meterRegistry)
                .increment();
    }

    private static String normalizeTag(String rawValue) {
        if (rawValue == null || rawValue.isBlank()) {
            return "UNKNOWN";
        }
        return rawValue.trim().toUpperCase(Locale.ROOT);
    }
}
