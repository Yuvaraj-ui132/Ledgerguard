package com.ledgerguard.triage;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ledgerguard.audit.AuditRecorder;
import com.ledgerguard.ledger.AccountView;
import com.ledgerguard.ledger.JournalEntryView;
import com.ledgerguard.ledger.LedgerFacade;
import com.ledgerguard.reconciliation.BreakStatus;
import com.ledgerguard.reconciliation.ReconciliationBreakView;
import com.ledgerguard.reconciliation.ReconciliationFacade;
import com.ledgerguard.shared.AuditHelper;
import com.ledgerguard.shared.ConflictException;
import com.ledgerguard.shared.LedgerGuardMetrics;
import com.ledgerguard.shared.ResourceNotFoundException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Service
@RequiredArgsConstructor
class TriageService implements TriageFacade {

    private final BreakTriageProposalRepository proposalRepository;
    private final ReconciliationFacade reconciliationFacade;
    private final LedgerFacade ledgerFacade;
    private final TriageModelClient triageModelClient;
    private final TriageInvestigationTools triageInvestigationTools;
    private final TriagePolicyGuardrailService guardrailService;
    private final PiiRedactor piiRedactor;
    private final AuditRecorder auditRecorder;
    private final ObjectMapper objectMapper;
    private final AuditHelper auditHelper;
    private final LedgerGuardMetrics metrics;

    @Override
    @Transactional
    public BreakTriageProposalView triageBreak(UUID breakId) {
        ReconciliationBreakView breakView = reconciliationFacade.findBreakById(breakId)
                .orElseThrow(() -> new ResourceNotFoundException("Reconciliation break not found: " + breakId));

        if (breakView.status() != BreakStatus.OPEN && breakView.status() != BreakStatus.AI_TRIAGED) {
            throw new ConflictException(
                    "Break " + breakId + " cannot be triaged in status " + breakView.status()
            );
        }

        List<AccountView> accounts = ledgerFacade.listAccounts();
        JournalEntryView candidateEntry = ledgerFacade.findEntryByReferenceId(breakView.externalReference())
                .orElse(null);

        long startNanos = System.nanoTime();
        List<ResolvedBreakPrecedent> historicalPrecedents = triageInvestigationTools.findSimilarResolvedBreaks(
                breakView.sourceProvider(),
                breakView.breakReason().name(),
                breakView.rawNarration()
        );
        TriageProposalOutput rawOutput = triageModelClient.proposeResolution(breakView, accounts, candidateEntry);
        int latencyMs = (int) Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);

        TriagePolicyGuardrailService.EvaluationResult evaluated =
                guardrailService.evaluate(breakView, rawOutput, accounts);

        List<Map<String, Object>> precedentEvidence = historicalPrecedents.stream()
                .map(p -> {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("breakId", p.breakId());
                    item.put("approvedAction", p.approvedAction());
                    item.put("debitAccountId", p.debitAccountId());
                    item.put("creditAccountId", p.creditAccountId());
                    item.put("similarity", p.similarity());
                    item.put("rationale", piiRedactor.redact(p.rationale()));
                    return item;
                })
                .toList();

        Map<String, Object> evidenceMap = new LinkedHashMap<>();
        evidenceMap.put("breakReason", breakView.breakReason().name());
        evidenceMap.put("sourceProvider", breakView.sourceProvider());
        evidenceMap.put("externalReference", breakView.externalReference());
        evidenceMap.put("variancePaise", breakView.variancePaise());
        evidenceMap.put("settledAmountPaise", breakView.settledAmountPaise());
        evidenceMap.put("reportedFeePaise", breakView.reportedFeePaise());
        evidenceMap.put("redactedNarration", piiRedactor.redact(breakView.rawNarration()));
        evidenceMap.put("candidateJournalEntryId", breakView.candidateJournalEntryId());
        evidenceMap.put("citedReferences", evaluated.citedReferences());
        evidenceMap.put("historicalPrecedents", precedentEvidence);
        JsonNode evidenceJson = objectMapper.valueToTree(evidenceMap);

        String sanitizedRationale = piiRedactor.redact(evaluated.rationale());

        BreakTriageProposalEntity saved = proposalRepository.save(new BreakTriageProposalEntity(
                breakId,
                evaluated.proposedAction(),
                evaluated.debitAccountId(),
                evaluated.creditAccountId(),
                evaluated.adjustmentAmountPaise(),
                evaluated.confidenceScore(),
                sanitizedRationale,
                evidenceJson,
                evaluated.guardrailStatus(),
                evaluated.guardrailNotes(),
                triageModelClient.modelId(),
                triageModelClient.promptVersion(),
                latencyMs,
                auditHelper.now()
        ));

        if (breakView.status() == BreakStatus.OPEN) {
            reconciliationFacade.transitionBreakStatus(breakId, BreakStatus.OPEN, BreakStatus.AI_TRIAGED);
        }

        BreakTriageProposalView view = toView(saved);
        auditRecorder.recordEvent("BREAK_TRIAGED", "TRIAGE_PROPOSAL", saved.getId(), view);
        if (metrics != null) {
            metrics.recordTriageDecision(evaluated.guardrailStatus().name());
        }
        return view;
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<BreakTriageProposalView> findProposalById(UUID proposalId) {
        if (proposalId == null) {
            return Optional.empty();
        }
        return proposalRepository.findById(proposalId).map(this::toView);
    }

    private BreakTriageProposalView toView(BreakTriageProposalEntity entity) {
        return new BreakTriageProposalView(
                entity.getId(),
                entity.getBreakId(),
                entity.getProposedAction(),
                entity.getDebitAccountId(),
                entity.getCreditAccountId(),
                entity.getAdjustmentAmountPaise(),
                entity.getConfidenceScore(),
                entity.getRationale(),
                entity.getEvidenceJson(),
                entity.getGuardrailStatus(),
                entity.getGuardrailNotes(),
                entity.getModelId(),
                entity.getPromptVersion(),
                entity.getLatencyMs(),
                entity.getCreatedAt()
        );
    }
}
