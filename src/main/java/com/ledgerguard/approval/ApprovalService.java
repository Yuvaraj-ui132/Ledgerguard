package com.ledgerguard.approval;

import com.ledgerguard.audit.AuditRecorder;
import com.ledgerguard.ledger.AccountView;
import com.ledgerguard.ledger.EntryType;
import com.ledgerguard.ledger.JournalReversedEvent;
import com.ledgerguard.ledger.LedgerFacade;
import com.ledgerguard.ledger.PostJournalCommand;
import com.ledgerguard.ledger.PostedJournalResult;
import com.ledgerguard.ledger.PostingCommand;
import com.ledgerguard.ledger.PostingDirection;
import com.ledgerguard.outbox.OutboxPublisher;
import com.ledgerguard.reconciliation.BreakReason;
import com.ledgerguard.reconciliation.BreakStatus;
import com.ledgerguard.reconciliation.ReconciliationBreakView;
import com.ledgerguard.reconciliation.ReconciliationFacade;
import com.ledgerguard.shared.AuditHelper;
import com.ledgerguard.shared.BusinessRuleViolationException;
import com.ledgerguard.shared.ConflictException;
import com.ledgerguard.shared.LedgerGuardMetrics;
import com.ledgerguard.shared.ResourceNotFoundException;
import com.ledgerguard.triage.BreakMemoryRecorder;
import com.ledgerguard.triage.BreakTriageProposalView;
import com.ledgerguard.triage.GuardrailStatus;
import com.ledgerguard.triage.ProposedAction;
import com.ledgerguard.triage.TriageFacade;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.EventListener;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

@Service
class ApprovalService implements ApprovalFacade {

    private final AdjustmentApprovalRepository approvalRepository;
    private final TriageFacade triageFacade;
    private final BreakMemoryRecorder breakMemoryRecorder;
    private final ReconciliationFacade reconciliationFacade;
    private final LedgerFacade ledgerFacade;
    private final OutboxPublisher outboxPublisher;
    private final AuditRecorder auditRecorder;
    private final AuditHelper auditHelper;
    private final LedgerGuardMetrics metrics;

    ApprovalService(
            AdjustmentApprovalRepository approvalRepository,
            TriageFacade triageFacade,
            BreakMemoryRecorder breakMemoryRecorder,
            ReconciliationFacade reconciliationFacade,
            LedgerFacade ledgerFacade,
            OutboxPublisher outboxPublisher,
            AuditRecorder auditRecorder,
            AuditHelper auditHelper) {
        this(approvalRepository, triageFacade, breakMemoryRecorder, reconciliationFacade,
                ledgerFacade, outboxPublisher, auditRecorder, auditHelper, null);
    }

    @Autowired
    ApprovalService(
            AdjustmentApprovalRepository approvalRepository,
            TriageFacade triageFacade,
            BreakMemoryRecorder breakMemoryRecorder,
            ReconciliationFacade reconciliationFacade,
            LedgerFacade ledgerFacade,
            OutboxPublisher outboxPublisher,
            AuditRecorder auditRecorder,
            AuditHelper auditHelper,
            @Autowired(required = false) LedgerGuardMetrics metrics) {
        this.approvalRepository = approvalRepository;
        this.triageFacade = triageFacade;
        this.breakMemoryRecorder = breakMemoryRecorder;
        this.reconciliationFacade = reconciliationFacade;
        this.ledgerFacade = ledgerFacade;
        this.outboxPublisher = outboxPublisher;
        this.auditRecorder = auditRecorder;
        this.auditHelper = auditHelper;
        this.metrics = metrics;
    }

    @Override
    @Transactional
    public AdjustmentApprovalView submitForApproval(UUID proposalId, String makerUserId, String makerComment) {
        if (proposalId == null) {
            throw new IllegalArgumentException("proposalId must not be null");
        }
        if (makerUserId == null || makerUserId.isBlank()) {
            throw new IllegalArgumentException("makerUserId must not be blank");
        }

        BreakTriageProposalView proposal = triageFacade.findProposalById(proposalId)
                .orElseThrow(() -> new ResourceNotFoundException("Triage proposal not found: " + proposalId));

        if (proposal.guardrailStatus() == GuardrailStatus.BLOCKED_BY_GUARDRAIL
                || proposal.proposedAction() == ProposedAction.ESCALATE_MANUAL_INVESTIGATION) {
            throw new BusinessRuleViolationException(
                    "Proposal " + proposalId + " cannot be submitted for approval (guardrailStatus="
                            + proposal.guardrailStatus() + ", action=" + proposal.proposedAction() + ")"
            );
        }

        if (approvalRepository.existsByProposalId(proposalId)) {
            throw new ConflictException("Approval request already exists for proposal " + proposalId);
        }
        if (approvalRepository.existsByBreakIdAndStatusIn(
                proposal.breakId(),
                List.of(ApprovalStatus.PENDING_CHECKER, ApprovalStatus.APPROVED_AND_POSTED))) {
            throw new BusinessRuleViolationException(
                    "Approval request already pending or approved for break " + proposal.breakId());
        }

        ReconciliationBreakView breakView = resolveBreakView(proposal.breakId());
        validateBreakNotDuplicate(breakView);
        validateProposalAccountsCurrency(breakView, proposal);

        reconciliationFacade.transitionBreakStatus(
                proposal.breakId(),
                BreakStatus.AI_TRIAGED,
                BreakStatus.PENDING_APPROVAL
        );

        String normalizedMakerComment = (makerComment != null && !makerComment.isBlank()) ? makerComment.trim() : null;
        AdjustmentApprovalEntity saved = approvalRepository.save(new AdjustmentApprovalEntity(
                proposalId,
                proposal.breakId(),
                makerUserId.trim(),
                normalizedMakerComment,
                auditHelper.now()
        ));
        AdjustmentApprovalView view = toView(saved);
        auditRecorder.recordEvent("APPROVAL_SUBMITTED", "ADJUSTMENT_APPROVAL", saved.getId(), view);
        return view;
    }

    @Override
    @Transactional
    public AdjustmentApprovalView decide(
            UUID approvalId,
            String checkerUserId,
            ApprovalDecision decision,
            String checkerComment) {
        if (approvalId == null) {
            throw new IllegalArgumentException("approvalId must not be null");
        }
        if (checkerUserId == null || checkerUserId.isBlank()) {
            throw new IllegalArgumentException("checkerUserId must not be blank");
        }
        if (decision == null) {
            throw new IllegalArgumentException("decision must not be null");
        }

        AdjustmentApprovalEntity approval = approvalRepository.findByIdForUpdate(approvalId)
                .orElseThrow(() -> new ResourceNotFoundException("Approval request not found: " + approvalId));

        if (approval.getStatus() != ApprovalStatus.PENDING_CHECKER) {
            throw new ConflictException(
                    "Approval " + approvalId + " is already in terminal status " + approval.getStatus()
            );
        }

        String normalizedChecker = checkerUserId.trim();
        if (normalizedChecker.equalsIgnoreCase(approval.getMakerUserId().trim())) {
            throw new BusinessRuleViolationException("Maker and Checker must be distinct operators");
        }

        String normalizedCheckerComment = (checkerComment != null && !checkerComment.isBlank())
                ? checkerComment.trim()
                : null;
        if (decision == ApprovalDecision.REJECT && normalizedCheckerComment == null) {
            throw new IllegalArgumentException("checkerComment must not be blank when rejecting an approval request");
        }

        BreakTriageProposalView proposal = triageFacade.findProposalById(approval.getProposalId())
                .orElseThrow(() -> new ResourceNotFoundException(
                        "Triage proposal not found: " + approval.getProposalId()));

        approval.setCheckerUserId(normalizedChecker);
        approval.setCheckerComment(normalizedCheckerComment);
        approval.setDecidedAt(auditHelper.now());

        if (decision == ApprovalDecision.APPROVE) {
            if (proposal.guardrailStatus() == GuardrailStatus.BLOCKED_BY_GUARDRAIL
                    || !proposal.proposedAction().requiresJournalPosting()) {
                throw new BusinessRuleViolationException(
                        "Blocked or non-posting proposal cannot be approved for ledger posting"
                );
            }
            if (proposal.guardrailStatus() == GuardrailStatus.REQUIRES_SENIOR_APPROVAL
                    && !hasSeniorApprovalAuthority()) {
                throw new AccessDeniedException(
                        "Proposals marked REQUIRES_SENIOR_APPROVAL require SENIOR_CHECKER or ADMIN role"
                );
            }

            if (approvalRepository.existsOtherByBreakIdAndStatusIn(
                    approval.getBreakId(),
                    approval.getId(),
                    List.of(ApprovalStatus.APPROVED_AND_POSTED))) {
                throw new BusinessRuleViolationException(
                        "Adjustment already approved and posted for break " + approval.getBreakId());
            }

            ReconciliationBreakView preApprovalBreak = resolveBreakView(approval.getBreakId());
            validateBreakNotDuplicate(preApprovalBreak);
            validateProposalAccountsCurrency(preApprovalBreak, proposal);
            String adjustmentCurrency = preApprovalBreak != null
                    ? normalizeCurrency(preApprovalBreak.currency())
                    : null;

            String adjustmentReferenceId = nextAdjustmentReferenceId(approval.getBreakId());
            PostedJournalResult posted = ledgerFacade.postJournalEntry(new PostJournalCommand(
                    adjustmentReferenceId,
                    "Approved break adjustment (" + proposal.proposedAction() + ") for break "
                            + approval.getBreakId() + " [approvalId=" + approval.getId() + "]",
                    EntryType.ADJUSTMENT,
                    adjustmentCurrency,
                    normalizedChecker,
                    List.of(
                            new PostingCommand(
                                    proposal.debitAccountId(),
                                    PostingDirection.DEBIT,
                                    proposal.adjustmentAmountPaise()
                            ),
                            new PostingCommand(
                                    proposal.creditAccountId(),
                                    PostingDirection.CREDIT,
                                    proposal.adjustmentAmountPaise()
                            )
                    )
            ));

            approval.setStatus(ApprovalStatus.APPROVED_AND_POSTED);
            approval.setPostedJournalEntryId(posted.journalEntryId());
            approvalRepository.save(approval);

            reconciliationFacade.transitionBreakStatus(
                    approval.getBreakId(),
                    BreakStatus.PENDING_APPROVAL,
                    BreakStatus.RESOLVED
            );

            ReconciliationBreakView resolvedBreak = reconciliationFacade.getBreak(approval.getBreakId());
            String combinedRationale = (checkerComment != null && !checkerComment.isBlank())
                    ? proposal.rationale() + " | Checker (" + normalizedChecker + "): " + checkerComment.trim()
                    : proposal.rationale();
            breakMemoryRecorder.recordApprovedBreakResolution(
                    resolvedBreak.id(),
                    resolvedBreak.sourceProvider(),
                    resolvedBreak.breakReason().name(),
                    resolvedBreak.rawNarration(),
                    proposal.proposedAction(),
                    proposal.debitAccountId(),
                    proposal.creditAccountId(),
                    combinedRationale
            );

            AdjustmentApprovalView view = toView(approval);
            outboxPublisher.enqueue(
                    "ADJUSTMENT_APPROVAL",
                    approval.getId(),
                    "BreakAdjustmentApproved",
                    view
            );
            auditRecorder.recordEvent("APPROVAL_DECIDED", "ADJUSTMENT_APPROVAL", approval.getId(), view);
            if (metrics != null) {
                metrics.recordApprovalDecision(decision.name());
            }
            return view;
        }

        approval.setStatus(ApprovalStatus.REJECTED);
        approvalRepository.save(approval);
        reconciliationFacade.transitionBreakStatus(
                approval.getBreakId(),
                BreakStatus.PENDING_APPROVAL,
                BreakStatus.AI_TRIAGED
        );
        AdjustmentApprovalView view = toView(approval);
        auditRecorder.recordEvent("APPROVAL_DECIDED", "ADJUSTMENT_APPROVAL", approval.getId(), view);
        if (metrics != null) {
            metrics.recordApprovalDecision(decision.name());
        }
        return view;
    }

    @Override
    @Transactional(readOnly = true)
    public List<AdjustmentApprovalView> listApprovals(ApprovalStatus status) {
        List<AdjustmentApprovalEntity> entities = (status != null)
                ? approvalRepository.findByStatusOrderByCreatedAtAsc(status)
                : approvalRepository.findAllByOrderByCreatedAtAsc();
        return entities.stream().map(this::toView).toList();
    }

    @Override
    @Transactional(readOnly = true)
    public Page<AdjustmentApprovalView> listApprovals(String status, int page, int size) {
        int safePage = Math.max(0, page);
        int safeSize = Math.min(100, Math.max(1, size));
        Pageable pageable = PageRequest.of(safePage, safeSize, Sort.by(Sort.Direction.DESC, "createdAt"));

        ApprovalStatus parsedStatus = parseStatus(status);
        Page<AdjustmentApprovalEntity> approvalsPage = (parsedStatus != null)
                ? approvalRepository.findByStatus(parsedStatus, pageable)
                : approvalRepository.findAll(pageable);
        return approvalsPage.map(this::toView);
    }

    @EventListener
    @Transactional
    public void onJournalReversed(JournalReversedEvent event) {
        if (event == null || event.reversedJournalId() == null) {
            return;
        }
        List<AdjustmentApprovalEntity> postedApprovals = approvalRepository.findByPostedJournalEntryIdAndStatus(
                event.reversedJournalId(),
                ApprovalStatus.APPROVED_AND_POSTED);
        for (AdjustmentApprovalEntity approval : postedApprovals) {
            approval.setStatus(ApprovalStatus.SUPERSEDED);
            approvalRepository.save(approval);

            Map<String, Object> auditPayload = new LinkedHashMap<>();
            auditPayload.put("approvalId", approval.getId());
            auditPayload.put("breakId", approval.getBreakId());
            auditPayload.put("originalJournalId", event.reversedJournalId());
            auditPayload.put("reversalJournalId", event.reversalJournalId());
            auditPayload.put("originalReferenceId", event.originalReferenceId());
            auditPayload.put("reversalReason", event.reversalReason());
            auditPayload.put("newStatus", ApprovalStatus.SUPERSEDED.name());
            auditRecorder.recordEvent(
                    "APPROVAL_SUPERSEDED",
                    "ADJUSTMENT_APPROVAL",
                    approval.getId(),
                    auditPayload);

            breakMemoryRecorder.invalidatePrecedentForBreak(approval.getBreakId());
            reconciliationFacade.reopenBreakFromReversedAdjustment(
                    approval.getBreakId(),
                    event.reversedJournalId(),
                    event.reversalJournalId(),
                    event.reversalReason());
        }
    }

    private String nextAdjustmentReferenceId(UUID breakId) {
        int supersededCount = approvalRepository.countByBreakIdAndStatus(breakId, ApprovalStatus.SUPERSEDED);
        if (supersededCount <= 0) {
            return "ADJ-" + breakId;
        }
        return "ADJ-" + breakId + "-" + (supersededCount + 1);
    }

    private ReconciliationBreakView resolveBreakView(UUID breakId) {
        return reconciliationFacade.findBreakById(breakId)
                .orElseGet(() -> reconciliationFacade.getBreak(breakId));
    }

    private void validateBreakNotDuplicate(ReconciliationBreakView breakView) {
        if (breakView == null) {
            return;
        }
        if (breakView.breakReason() == BreakReason.DUPLICATE_SETTLEMENT) {
            throw new BusinessRuleViolationException(
                    "Duplicate settlement break " + breakView.id() + " cannot be submitted or approved");
        }
        if (reconciliationFacade.hasSettledOrPendingDuplicate(
                breakView.id(),
                breakView.sourceProvider(),
                breakView.externalReference())) {
            throw new BusinessRuleViolationException(
                    "Settlement reference " + breakView.externalReference()
                            + " for provider " + breakView.sourceProvider()
                            + " is already resolved, settled, or pending approval");
        }
    }

    private void validateProposalAccountsCurrency(ReconciliationBreakView breakView, BreakTriageProposalView proposal) {
        if (breakView == null) {
            return;
        }
        String breakCurrency = normalizeCurrency(breakView.currency());
        validateAccountCurrency(proposal.debitAccountId(), breakCurrency, "debit");
        validateAccountCurrency(proposal.creditAccountId(), breakCurrency, "credit");
    }

    private void validateAccountCurrency(UUID accountId, String breakCurrency, String legName) {
        if (accountId == null) {
            return;
        }
        AccountView account = ledgerFacade.getAccount(accountId);
        if (account == null) {
            return;
        }
        String accountCurrency = normalizeCurrency(account.currency());
        if (!accountCurrency.equals(breakCurrency)) {
            throw new BusinessRuleViolationException(
                    "Cross-currency adjustment rejected: " + legName + " account " + account.code()
                            + " currency " + accountCurrency + " does not match break currency " + breakCurrency
            );
        }
    }

    private static String normalizeCurrency(String rawCurrency) {
        return (rawCurrency == null || rawCurrency.isBlank())
                ? "INR"
                : rawCurrency.trim().toUpperCase(Locale.ROOT);
    }

    private static ApprovalStatus parseStatus(String rawStatus) {
        if (rawStatus == null || rawStatus.isBlank()) {
            return null;
        }
        try {
            return ApprovalStatus.valueOf(rawStatus.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Invalid approval status: " + rawStatus);
        }
    }

    private boolean hasSeniorApprovalAuthority() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null) {
            return false;
        }
        return authentication.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .anyMatch(authority -> "ROLE_SENIOR_CHECKER".equals(authority) || "ROLE_ADMIN".equals(authority));
    }

    private AdjustmentApprovalView toView(AdjustmentApprovalEntity entity) {
        return new AdjustmentApprovalView(
                entity.getId(),
                entity.getProposalId(),
                entity.getBreakId(),
                entity.getMakerUserId(),
                entity.getMakerComment(),
                entity.getCheckerUserId(),
                entity.getCheckerComment(),
                entity.getStatus(),
                entity.getPostedJournalEntryId(),
                entity.getCreatedAt(),
                entity.getDecidedAt()
        );
    }
}
