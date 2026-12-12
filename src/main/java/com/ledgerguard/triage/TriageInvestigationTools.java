package com.ledgerguard.triage;

import com.ledgerguard.ledger.AccountView;
import com.ledgerguard.ledger.JournalEntryView;
import com.ledgerguard.ledger.LedgerFacade;
import com.ledgerguard.reconciliation.ReconciliationBreakView;
import com.ledgerguard.reconciliation.ReconciliationFacade;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;

/**
 * Read-only Spring AI tool suite for investigating reconciliation breaks without ledger mutation capability.
 */
@Component
@RequiredArgsConstructor
class TriageInvestigationTools {

    static final int MAX_PRECEDENTS = 3;
    static final double MIN_PRECEDENT_SIMILARITY = 0.55;

    private final ReconciliationFacade reconciliationFacade;
    private final LedgerFacade ledgerFacade;
    private final BreakMemoryService breakMemoryService;
    private final PiiRedactor piiRedactor;

    @Tool(description = "Fetch full reconciliation break details including settlement narration, fee, and variance")
    ReconciliationBreakView getBreakDetails(@ToolParam(description = "UUID of the reconciliation break") UUID breakId) {
        return reconciliationFacade.findBreakById(breakId)
                .map(this::redactBreakView)
                .orElse(null);
    }

    @Tool(description = "Lookup a candidate posted journal entry by external reference ID")
    JournalEntryView getCandidateJournalByReference(
            @ToolParam(description = "Payment or settlement reference ID") String referenceId) {
        return ledgerFacade.findEntryByReferenceId(referenceId)
                .map(this::redactJournalEntryView)
                .orElse(null);
    }

    @Tool(description = "List active chart-of-accounts entries with IDs, codes, types, and current balances")
    List<AccountView> listLedgerAccounts() {
        return ledgerFacade.listAccounts().stream()
                .map(this::redactAccountView)
                .toList();
    }

    @Tool(description = "Find up to 3 historically approved break resolutions matching provider, break reason, and narration")
    List<ResolvedBreakPrecedent> findSimilarResolvedBreaks(
            @ToolParam(description = "Settlement source provider name") String provider,
            @ToolParam(description = "Reconciliation break reason name") String breakReason,
            @ToolParam(description = "Settlement raw narration text") String rawNarration) {
        return breakMemoryService.findSimilarPrecedents(
                        piiRedactor.redact(provider),
                        breakReason,
                        piiRedactor.redact(rawNarration),
                        MAX_PRECEDENTS,
                        MIN_PRECEDENT_SIMILARITY
                ).stream()
                .map(this::redactPrecedent)
                .toList();
    }

    private ReconciliationBreakView redactBreakView(ReconciliationBreakView view) {
        return new ReconciliationBreakView(
                view.id(),
                view.batchId(),
                view.settlementItemId(),
                piiRedactor.redact(view.sourceProvider()),
                piiRedactor.redact(view.externalReference()),
                view.settledAmountPaise(),
                view.reportedFeePaise(),
                view.currency(),
                view.settledAt(),
                piiRedactor.redact(view.rawNarration()),
                view.candidateJournalEntryId(),
                view.breakReason(),
                view.variancePaise(),
                view.status(),
                view.createdAt(),
                view.resolvedAt()
        );
    }

    private JournalEntryView redactJournalEntryView(JournalEntryView view) {
        return new JournalEntryView(
                view.id(),
                piiRedactor.redact(view.referenceId()),
                piiRedactor.redact(view.description()),
                view.entryType(),
                view.totalAmountPaise(),
                view.createdAt(),
                view.postings(),
                view.currency()
        );
    }

    private AccountView redactAccountView(AccountView account) {
        return new AccountView(
                account.id(),
                piiRedactor.redact(account.code()),
                piiRedactor.redact(account.name()),
                account.accountType(),
                account.currency(),
                account.balancePaise(),
                account.allowOverdraft(),
                account.createdAt()
        );
    }

    private ResolvedBreakPrecedent redactPrecedent(ResolvedBreakPrecedent precedent) {
        return new ResolvedBreakPrecedent(
                precedent.id(),
                precedent.breakId(),
                piiRedactor.redact(precedent.provider()),
                precedent.breakReason(),
                piiRedactor.redact(precedent.normalizedPattern()),
                precedent.approvedAction(),
                precedent.debitAccountId(),
                precedent.creditAccountId(),
                piiRedactor.redact(precedent.rationale()),
                precedent.similarity()
        );
    }
}
