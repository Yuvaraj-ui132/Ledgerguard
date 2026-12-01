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

    private final ReconciliationFacade reconciliationFacade;
    private final LedgerFacade ledgerFacade;

    @Tool(description = "Fetch full reconciliation break details including settlement narration, fee, and variance")
    ReconciliationBreakView getBreakDetails(@ToolParam(description = "UUID of the reconciliation break") UUID breakId) {
        return reconciliationFacade.findBreakById(breakId).orElse(null);
    }

    @Tool(description = "Lookup a candidate posted journal entry by external reference ID")
    JournalEntryView getCandidateJournalByReference(
            @ToolParam(description = "Payment or settlement reference ID") String referenceId) {
        return ledgerFacade.findEntryByReferenceId(referenceId).orElse(null);
    }

    @Tool(description = "List active chart-of-accounts entries with IDs, codes, types, and current balances")
    List<AccountView> listLedgerAccounts() {
        return ledgerFacade.listAccounts();
    }
}
