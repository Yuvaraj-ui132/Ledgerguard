package com.ledgerguard.ledger;

import com.ledgerguard.audit.AuditRecorder;
import com.ledgerguard.outbox.OutboxPublisher;
import com.ledgerguard.shared.AuditHelper;
import com.ledgerguard.shared.BusinessRuleViolationException;
import com.ledgerguard.shared.ConflictException;
import com.ledgerguard.shared.LedgerGuardMetrics;
import com.ledgerguard.shared.ResourceNotFoundException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import java.util.LinkedHashMap;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
class LedgerService implements LedgerFacade {

    static final long DEFAULT_SENIOR_APPROVAL_THRESHOLD_PAISE = 500_000L;
    static final int MAX_POSTINGS = 100;
    static final int MAX_DESCRIPTION_LENGTH = 2_000;

    private final AccountRepository accountRepository;
    private final JournalEntryRepository journalEntryRepository;
    private final JournalPostingRepository journalPostingRepository;
    private final OutboxPublisher outboxPublisher;
    private final AuditRecorder auditRecorder;
    private final AuditHelper auditHelper;
    private final LedgerGuardMetrics metrics;
    private final JournalReversalRequestRepository reversalRequestRepository;
    private final ApplicationEventPublisher eventPublisher;
    private final long seniorApprovalThresholdPaise;

    LedgerService(
            AccountRepository accountRepository,
            JournalEntryRepository journalEntryRepository,
            JournalPostingRepository journalPostingRepository,
            OutboxPublisher outboxPublisher,
            AuditRecorder auditRecorder,
            AuditHelper auditHelper) {
        this(accountRepository, journalEntryRepository, journalPostingRepository,
                outboxPublisher, auditRecorder, auditHelper, null, null, null, DEFAULT_SENIOR_APPROVAL_THRESHOLD_PAISE);
    }

    LedgerService(
            AccountRepository accountRepository,
            JournalEntryRepository journalEntryRepository,
            JournalPostingRepository journalPostingRepository,
            OutboxPublisher outboxPublisher,
            AuditRecorder auditRecorder,
            AuditHelper auditHelper,
            JournalReversalRequestRepository reversalRequestRepository) {
        this(accountRepository, journalEntryRepository, journalPostingRepository,
                outboxPublisher, auditRecorder, auditHelper, null, reversalRequestRepository, null, DEFAULT_SENIOR_APPROVAL_THRESHOLD_PAISE);
    }

    LedgerService(
            AccountRepository accountRepository,
            JournalEntryRepository journalEntryRepository,
            JournalPostingRepository journalPostingRepository,
            OutboxPublisher outboxPublisher,
            AuditRecorder auditRecorder,
            AuditHelper auditHelper,
            JournalReversalRequestRepository reversalRequestRepository,
            ApplicationEventPublisher eventPublisher,
            long seniorApprovalThresholdPaise) {
        this(accountRepository, journalEntryRepository, journalPostingRepository,
                outboxPublisher, auditRecorder, auditHelper, null, reversalRequestRepository,
                eventPublisher, seniorApprovalThresholdPaise);
    }

    @Autowired
    LedgerService(
            AccountRepository accountRepository,
            JournalEntryRepository journalEntryRepository,
            JournalPostingRepository journalPostingRepository,
            OutboxPublisher outboxPublisher,
            AuditRecorder auditRecorder,
            AuditHelper auditHelper,
            @Autowired(required = false) LedgerGuardMetrics metrics,
            @Autowired(required = false) JournalReversalRequestRepository reversalRequestRepository,
            @Autowired(required = false) ApplicationEventPublisher eventPublisher,
            @Value("${ledgerguard.approval.senior-threshold-paise:" + DEFAULT_SENIOR_APPROVAL_THRESHOLD_PAISE + "}")
            long seniorApprovalThresholdPaise) {
        this.accountRepository = accountRepository;
        this.journalEntryRepository = journalEntryRepository;
        this.journalPostingRepository = journalPostingRepository;
        this.outboxPublisher = outboxPublisher;
        this.auditRecorder = auditRecorder;
        this.auditHelper = auditHelper;
        this.metrics = metrics;
        this.reversalRequestRepository = reversalRequestRepository;
        this.eventPublisher = eventPublisher;
        this.seniorApprovalThresholdPaise = seniorApprovalThresholdPaise;
    }

    @Override
    @Transactional
    public AccountView createAccount(String code, String name, AccountType type, String currency) {
        return createAccount(code, name, type, currency, false);
    }

    @Override
    @Transactional
    public AccountView createAccount(
            String code,
            String name,
            AccountType type,
            String currency,
            boolean allowOverdraft) {
        if (code == null || code.isBlank()) {
            throw new IllegalArgumentException("Account code must not be blank");
        }
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("Account name must not be blank");
        }
        if (type == null) {
            throw new IllegalArgumentException("Account type must not be null");
        }
        if (allowOverdraft) {
            Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
            if (authentication != null && !hasRole("ROLE_ADMIN")) {
                throw new AccessDeniedException(
                        "Only ADMIN may create ledger accounts with allowOverdraft=true");
            }
        }

        String normalizedCode = code.trim();
        String normalizedCurrency = normalizeCurrency(currency);

        if (accountRepository.existsByCode(normalizedCode)) {
            throw new ConflictException("Account with code '" + normalizedCode + "' already exists");
        }

        AccountEntity saved = accountRepository.save(new AccountEntity(
                normalizedCode,
                name.trim(),
                type,
                normalizedCurrency,
                allowOverdraft,
                auditHelper.now()
        ));
        AccountView view = toAccountView(saved);
        auditRecorder.recordEvent("ACCOUNT_CREATED", "ACCOUNT", saved.getId(), view);
        return view;
    }

    @Override
    @Transactional(readOnly = true)
    public AccountView getAccount(UUID accountId) {
        if (accountId == null) {
            throw new IllegalArgumentException("accountId must not be null");
        }
        return accountRepository.findById(accountId)
                .map(this::toAccountView)
                .orElseThrow(() -> new ResourceNotFoundException("Account not found: " + accountId));
    }

    @Override
    @Transactional(readOnly = true)
    public List<AccountView> listAccounts() {
        return accountRepository.findAll(Sort.by(Sort.Direction.ASC, "code"))
                .stream()
                .map(this::toAccountView)
                .toList();
    }

    @Override
    @Transactional(readOnly = true)
    public Page<AccountView> listAccounts(int page, int size) {
        int safePage = Math.max(0, page);
        int safeSize = Math.min(100, Math.max(1, size));
        Pageable pageable = PageRequest.of(safePage, safeSize, Sort.by(Sort.Direction.ASC, "code"));
        return accountRepository.findAll(pageable).map(this::toAccountView);
    }

    @Override
    @Transactional
    public PostedJournalResult postJournalEntry(PostJournalCommand command) {
        validateCommand(command);

        if (journalEntryRepository.existsByReferenceId(command.referenceId().trim())) {
            throw new ConflictException("Journal entry with referenceId '" + command.referenceId() + "' already exists");
        }

        LockedAccountsResult locked = lockAndApplyPostings(command.postings(), command.currency(), command.entryType());
        List<AccountEntity> lockedAccounts = locked.accounts();
        String resolvedCurrency = locked.currency();

        Instant now = auditHelper.now();
        String actor = (command.createdBy() != null && !command.createdBy().isBlank())
                ? command.createdBy().trim()
                : auditHelper.currentActor();

        JournalEntryEntity savedEntry = journalEntryRepository.save(new JournalEntryEntity(
                command.referenceId().trim(),
                command.description().trim(),
                command.entryType(),
                resolvedCurrency,
                JournalStatus.POSTED,
                actor,
                now
        ));

        List<JournalPostingEntity> savedPostings = persistPostings(
                savedEntry.getId(), command.postings(), resolvedCurrency, now);
        accountRepository.saveAll(lockedAccounts);

        List<PostingSummary> summaries = toPostingSummaries(savedPostings);

        PostedJournalResult result = new PostedJournalResult(
                savedEntry.getId(),
                savedEntry.getReferenceId(),
                savedEntry.getEntryType(),
                savedEntry.getCreatedAt(),
                summaries
        );

        outboxPublisher.enqueue("JOURNAL_ENTRY", savedEntry.getId(), "JournalEntryPosted", result);
        auditRecorder.recordEvent("JOURNAL_ENTRY_POSTED", "JOURNAL_ENTRY", savedEntry.getId(), result);
        if (metrics != null) {
            metrics.recordJournalPosted(savedEntry.getEntryType().name());
        }
        return result;
    }

    @Override
    @Transactional
    public JournalEntryResponse reverseJournal(UUID originalJournalId, String reason, String idempotencyKey) {
        return reverseJournal(originalJournalId, reason, idempotencyKey, null);
    }

    @Override
    @Transactional
    public JournalEntryResponse reverseJournal(
            UUID originalJournalId,
            String reason,
            String idempotencyKey,
            String secondApprover) {
        throw new BusinessRuleViolationException(
                "Direct single-step journal reversal is disabled; submit a reversal request via "
                        + "POST /api/v1/journals/{id}/reversal-requests and approve via "
                        + "POST /api/v1/reversal-requests/{requestId}/approve"
        );
    }

    @Override
    @Transactional
    public ReversalRequestView requestReversal(UUID originalJournalId, String reason) {
        if (reversalRequestRepository == null) {
            throw new IllegalStateException("JournalReversalRequestRepository is not configured");
        }
        if (originalJournalId == null) {
            throw new IllegalArgumentException("originalJournalId must not be null");
        }
        if (reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("Reversal reason must not be blank");
        }

        JournalEntryEntity originalEntry = journalEntryRepository.findByIdForUpdate(originalJournalId)
                .orElseThrow(() -> new ResourceNotFoundException("Journal entry not found: " + originalJournalId));

        if (originalEntry.getEntryType() == EntryType.REVERSAL) {
            throw new ConflictException("Cannot reverse a REVERSAL journal entry: " + originalJournalId);
        }
        if (originalEntry.getStatus() == JournalStatus.REVERSED
                || journalEntryRepository.existsByReversedJournalId(originalJournalId)) {
            throw new ConflictException("Journal entry is already reversed: " + originalJournalId);
        }
        if (reversalRequestRepository.existsByJournalEntryIdAndStatus(
                originalJournalId, ReversalRequestStatus.PENDING)) {
            throw new ConflictException(
                    "A PENDING reversal request already exists for journal entry: " + originalJournalId);
        }

        String requestedBy = auditHelper.currentActor().trim();
        String normalizedReason = reason.trim();
        Instant now = auditHelper.now().truncatedTo(ChronoUnit.MICROS);

        JournalReversalRequestEntity saved;
        try {
            saved = reversalRequestRepository.save(new JournalReversalRequestEntity(
                    originalJournalId,
                    normalizedReason,
                    ReversalRequestStatus.PENDING,
                    requestedBy,
                    now
            ));
        } catch (DataIntegrityViolationException ex) {
            throw new ConflictException(
                    "A PENDING reversal request already exists for journal entry: " + originalJournalId);
        }

        Map<String, Object> auditPayload = new LinkedHashMap<>();
        auditPayload.put("reversalRequestId", saved.getId());
        auditPayload.put("journalEntryId", originalJournalId);
        auditPayload.put("referenceId", originalEntry.getReferenceId());
        auditPayload.put("entryType", originalEntry.getEntryType().name());
        auditPayload.put("requestedBy", requestedBy);
        auditPayload.put("reason", normalizedReason);
        auditRecorder.recordEvent("JOURNAL_REVERSAL_REQUESTED", "JOURNAL_REVERSAL_REQUEST", saved.getId(), auditPayload);

        return toReversalRequestView(saved, originalEntry);
    }

    @Override
    @Transactional
    public JournalEntryResponse approveReversal(UUID requestId, String idempotencyKey) {
        if (reversalRequestRepository == null) {
            throw new IllegalStateException("JournalReversalRequestRepository is not configured");
        }
        if (requestId == null) {
            throw new IllegalArgumentException("requestId must not be null");
        }

        JournalReversalRequestEntity reversalRequest = reversalRequestRepository.findByIdForUpdate(requestId)
                .orElseThrow(() -> new ResourceNotFoundException("Reversal request not found: " + requestId));

        UUID originalJournalId = reversalRequest.getJournalEntryId();
        String normalizedReason = reversalRequest.getReason().trim();
        String reversalReferenceId = buildReversalReferenceId(originalJournalId, idempotencyKey);

        if (idempotencyKey != null && !idempotencyKey.isBlank()) {
            Optional<JournalEntryEntity> existingByKey = journalEntryRepository
                    .findByReferenceIdIgnoreCase(reversalReferenceId);
            if (existingByKey.isPresent()) {
                JournalEntryEntity existing = existingByKey.get();
                if (!originalJournalId.equals(existing.getReversedJournalId())) {
                    throw new ConflictException(
                            "Idempotency-Key '" + idempotencyKey + "' was already used for a different journal reversal"
                    );
                }
                if (existing.getReversalReason() != null && !existing.getReversalReason().equals(normalizedReason)) {
                    throw new ConflictException(
                            "Idempotency-Key '" + idempotencyKey + "' was already used with a different reversal reason"
                    );
                }
                List<JournalPostingEntity> existingPostings =
                        journalPostingRepository.findByJournalEntryIdIn(List.of(existing.getId()));
                return toJournalEntryResponse(existing, existingPostings);
            }
        }

        if (reversalRequest.getStatus() != ReversalRequestStatus.PENDING) {
            throw new ConflictException(
                    "Reversal request " + requestId + " is already in terminal status " + reversalRequest.getStatus()
            );
        }

        JournalEntryEntity originalEntry = journalEntryRepository.findByIdForUpdate(originalJournalId)
                .orElseThrow(() -> new ResourceNotFoundException("Journal entry not found: " + originalJournalId));

        if (originalEntry.getEntryType() == EntryType.REVERSAL) {
            throw new ConflictException("Cannot reverse a REVERSAL journal entry: " + originalJournalId);
        }
        if (originalEntry.getStatus() == JournalStatus.REVERSED
                || journalEntryRepository.existsByReversedJournalId(originalJournalId)) {
            throw new ConflictException("Journal entry is already reversed: " + originalJournalId);
        }

        String approver = auditHelper.currentActor().trim();
        String requestedBy = reversalRequest.getRequestedBy() == null ? "" : reversalRequest.getRequestedBy().trim();
        String originalCreator = originalEntry.getCreatedBy() == null ? "" : originalEntry.getCreatedBy().trim();

        if (!requestedBy.isEmpty() && approver.equalsIgnoreCase(requestedBy)) {
            throw new BusinessRuleViolationException(
                    "Two-person separation violation: reversal approver '" + approver
                            + "' must be distinct from reversal requester '" + requestedBy + "'"
            );
        }
        if (!originalCreator.isEmpty() && approver.equalsIgnoreCase(originalCreator)) {
            throw new BusinessRuleViolationException(
                    "Two-person separation violation: reversal approver '" + approver
                            + "' must be distinct from original journal creator '" + originalCreator + "'"
            );
        }

        List<JournalPostingEntity> originalPostings =
                journalPostingRepository.findByJournalEntryIdIn(List.of(originalJournalId));
        if (originalPostings.size() < 2) {
            throw new IllegalStateException("Original journal entry has fewer than 2 postings: " + originalJournalId);
        }

        long grossAmountPaise = originalPostings.stream()
                .filter(p -> p.getDirection() == PostingDirection.DEBIT)
                .mapToLong(JournalPostingEntity::getAmountPaise)
                .reduce(0L, Math::addExact);
        if (grossAmountPaise > seniorApprovalThresholdPaise && !hasSeniorApprovalAuthority()) {
            throw new AccessDeniedException(
                    "Reversal of high-value journal " + originalJournalId + " (" + grossAmountPaise
                            + " paise > senior threshold " + seniorApprovalThresholdPaise
                            + " paise) requires SENIOR_CHECKER or ADMIN role"
            );
        }

        String originalCurrency = normalizeCurrency(originalEntry.getCurrency());
        List<PostingCommand> flippedPostings = originalPostings.stream()
                .map(p -> new PostingCommand(
                        p.getAccountId(),
                        p.getDirection() == PostingDirection.DEBIT ? PostingDirection.CREDIT : PostingDirection.DEBIT,
                        p.getAmountPaise(),
                        originalCurrency
                ))
                .toList();

        LockedAccountsResult locked = lockAndApplyPostings(flippedPostings, originalCurrency, EntryType.REVERSAL);
        List<AccountEntity> lockedAccounts = locked.accounts();

        Instant now = auditHelper.now().truncatedTo(ChronoUnit.MICROS);
        originalEntry.setStatus(JournalStatus.REVERSED);
        originalEntry.setReversedBy(requestedBy);
        originalEntry.setReversalApprovedBy(approver);
        journalEntryRepository.save(originalEntry);

        String reversalDescription = "Reversal of " + originalEntry.getReferenceId() + ": " + normalizedReason;
        JournalEntryEntity reversalEntity = new JournalEntryEntity(
                reversalReferenceId,
                reversalDescription,
                EntryType.REVERSAL,
                originalCurrency,
                JournalStatus.POSTED,
                originalJournalId,
                normalizedReason,
                approver,
                now
        );
        reversalEntity.setReversedBy(requestedBy);
        reversalEntity.setReversalApprovedBy(approver);
        JournalEntryEntity savedReversal = journalEntryRepository.save(reversalEntity);

        List<JournalPostingEntity> savedPostings = persistPostings(
                savedReversal.getId(), flippedPostings, originalCurrency, now);
        accountRepository.saveAll(lockedAccounts);

        reversalRequest.setStatus(ReversalRequestStatus.APPROVED);
        reversalRequest.setApprovedBy(approver);
        reversalRequest.setApprovedAt(now);
        reversalRequest.setReversalJournalId(savedReversal.getId());
        reversalRequestRepository.save(reversalRequest);

        JournalEntryResponse response = toJournalEntryResponse(savedReversal, savedPostings);
        outboxPublisher.enqueue("JOURNAL_ENTRY", savedReversal.getId(), "JournalEntryReversed", response);

        Map<String, Object> auditPayload = new LinkedHashMap<>();
        auditPayload.put("journalEntryId", savedReversal.getId());
        auditPayload.put("referenceId", savedReversal.getReferenceId());
        auditPayload.put("entryType", savedReversal.getEntryType().name());
        auditPayload.put("currency", originalCurrency);
        auditPayload.put("reversedJournalId", originalJournalId);
        auditPayload.put("reversalReason", normalizedReason);
        auditPayload.put("reversalRequestId", reversalRequest.getId());
        auditPayload.put("requestedBy", requestedBy);
        auditPayload.put("approvedBy", approver);
        auditPayload.put("createdAt", savedReversal.getCreatedAt());
        auditPayload.put("postings", response.postings());
        auditRecorder.recordEvent("JOURNAL_ENTRY_REVERSED", "JOURNAL_ENTRY", savedReversal.getId(), auditPayload);

        if (eventPublisher != null) {
            eventPublisher.publishEvent(new JournalReversedEvent(
                    originalJournalId,
                    savedReversal.getId(),
                    originalEntry.getReferenceId(),
                    originalEntry.getEntryType(),
                    normalizedReason,
                    now
            ));
        }

        if (metrics != null) {
            metrics.recordJournalPosted(savedReversal.getEntryType().name());
        }
        return response;
    }

    private static boolean hasSeniorApprovalAuthority() {
        return hasRole("ROLE_SENIOR_CHECKER") || hasRole("ROLE_ADMIN");
    }

    private static boolean hasRole(String expectedRole) {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null) {
            return false;
        }
        return authentication.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .anyMatch(expectedRole::equals);
    }

    @Override
    @Transactional
    public ReversalRequestView rejectReversal(UUID requestId, String reason) {
        if (reversalRequestRepository == null) {
            throw new IllegalStateException("JournalReversalRequestRepository is not configured");
        }
        if (requestId == null) {
            throw new IllegalArgumentException("requestId must not be null");
        }

        JournalReversalRequestEntity reversalRequest = reversalRequestRepository.findByIdForUpdate(requestId)
                .orElseThrow(() -> new ResourceNotFoundException("Reversal request not found: " + requestId));

        if (reversalRequest.getStatus() != ReversalRequestStatus.PENDING) {
            throw new ConflictException(
                    "Reversal request " + requestId + " is already in terminal status " + reversalRequest.getStatus()
            );
        }

        String rejectedBy = auditHelper.currentActor().trim();
        String rejectionReason = (reason != null && !reason.isBlank()) ? reason.trim() : null;
        Instant now = auditHelper.now().truncatedTo(ChronoUnit.MICROS);

        reversalRequest.setStatus(ReversalRequestStatus.REJECTED);
        reversalRequest.setApprovedBy(rejectedBy);
        reversalRequest.setApprovedAt(now);
        JournalReversalRequestEntity saved = reversalRequestRepository.save(reversalRequest);

        JournalEntryEntity originalEntry = journalEntryRepository.findById(saved.getJournalEntryId()).orElse(null);

        Map<String, Object> auditPayload = new LinkedHashMap<>();
        auditPayload.put("reversalRequestId", saved.getId());
        auditPayload.put("journalEntryId", saved.getJournalEntryId());
        auditPayload.put("referenceId", originalEntry != null ? originalEntry.getReferenceId() : null);
        auditPayload.put("requestedBy", saved.getRequestedBy());
        auditPayload.put("rejectedBy", rejectedBy);
        auditPayload.put("approvedBy", rejectedBy);
        auditPayload.put("approvedAt", now);
        auditPayload.put("rejectionReason", rejectionReason);
        auditPayload.put("status", ReversalRequestStatus.REJECTED.name());
        auditRecorder.recordEvent("JOURNAL_REVERSAL_REJECTED", "JOURNAL_REVERSAL_REQUEST", saved.getId(), auditPayload);

        return toReversalRequestView(saved, originalEntry);
    }

    @Override
    @Transactional(readOnly = true)
    public Page<ReversalRequestView> listReversalRequests(String status, int page, int size) {
        if (reversalRequestRepository == null) {
            throw new IllegalStateException("JournalReversalRequestRepository is not configured");
        }
        int safePage = Math.max(0, page);
        int safeSize = Math.min(100, Math.max(1, size));
        Pageable pageable = PageRequest.of(safePage, safeSize, Sort.by(Sort.Direction.DESC, "requestedAt"));
        ReversalRequestStatus parsedStatus = parseReversalStatus(status);
        Page<JournalReversalRequestEntity> requestsPage = (parsedStatus != null)
                ? reversalRequestRepository.findByStatus(parsedStatus, pageable)
                : reversalRequestRepository.findAll(pageable);
        if (requestsPage.isEmpty()) {
            return Page.empty(pageable);
        }
        List<UUID> journalIds = requestsPage.getContent().stream()
                .map(JournalReversalRequestEntity::getJournalEntryId)
                .distinct()
                .toList();
        Map<UUID, JournalEntryEntity> entriesById = journalEntryRepository.findAllById(journalIds).stream()
                .collect(Collectors.toMap(JournalEntryEntity::getId, Function.identity()));
        return requestsPage.map(req -> toReversalRequestView(req, entriesById.get(req.getJournalEntryId())));
    }

    private static ReversalRequestStatus parseReversalStatus(String rawStatus) {
        if (rawStatus == null || rawStatus.isBlank()) {
            return null;
        }
        try {
            return ReversalRequestStatus.valueOf(rawStatus.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Invalid reversal request status: " + rawStatus);
        }
    }

    private ReversalRequestView toReversalRequestView(
            JournalReversalRequestEntity request,
            JournalEntryEntity originalEntry) {
        return new ReversalRequestView(
                request.getId(),
                request.getJournalEntryId(),
                originalEntry != null ? originalEntry.getReferenceId() : null,
                originalEntry != null ? originalEntry.getEntryType() : null,
                originalEntry != null ? normalizeCurrency(originalEntry.getCurrency()) : null,
                request.getReason(),
                request.getStatus(),
                request.getRequestedBy(),
                request.getRequestedAt(),
                request.getApprovedBy(),
                request.getApprovedAt(),
                request.getReversalJournalId()
        );
    }

    @Override
    @Transactional(readOnly = true)
    public List<JournalEntryView> findEntriesForReconciliation(
            EntryType entryType,
            Instant fromInclusive,
            Instant toInclusive) {
        if (entryType == null || fromInclusive == null || toInclusive == null) {
            throw new IllegalArgumentException("entryType, fromInclusive, and toInclusive must not be null");
        }
        List<JournalEntryEntity> entries = journalEntryRepository
                .findByEntryTypeAndStatusAndCreatedAtBetweenOrderByCreatedAtAsc(
                        entryType,
                        JournalStatus.POSTED,
                        fromInclusive,
                        toInclusive
                );
        if (entries.isEmpty()) {
            return List.of();
        }
        Map<UUID, List<JournalPostingEntity>> postingsByEntry = fetchPostingsGroupedByEntry(entries);

        return entries.stream()
                .map(entry -> toJournalEntryView(entry, postingsByEntry.getOrDefault(entry.getId(), List.of())))
                .toList();
    }

    @Override
    @Transactional(readOnly = true)
    public Page<JournalEntryView> listRecentJournals(int page, int size) {
        int safePage = Math.max(0, page);
        int safeSize = Math.min(100, Math.max(1, size));
        Pageable pageable = PageRequest.of(safePage, safeSize, Sort.by(Sort.Direction.DESC, "createdAt"));
        Page<JournalEntryEntity> entriesPage = journalEntryRepository.findAll(pageable);
        if (entriesPage.isEmpty()) {
            return Page.empty(pageable);
        }
        Map<UUID, List<JournalPostingEntity>> postingsByEntry = fetchPostingsGroupedByEntry(entriesPage.getContent());
        return entriesPage.map(entry -> toJournalEntryView(
                entry,
                postingsByEntry.getOrDefault(entry.getId(), List.of())
        ));
    }

    private Map<UUID, List<JournalPostingEntity>> fetchPostingsGroupedByEntry(List<JournalEntryEntity> entries) {
        List<UUID> entryIds = entries.stream().map(JournalEntryEntity::getId).toList();
        return journalPostingRepository.findByJournalEntryIdIn(entryIds)
                .stream()
                .collect(Collectors.groupingBy(JournalPostingEntity::getJournalEntryId));
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<JournalEntryView> findEntryByReferenceId(String referenceId) {
        if (referenceId == null || referenceId.isBlank()) {
            return Optional.empty();
        }
        return journalEntryRepository.findByReferenceIdIgnoreCase(referenceId.trim())
                .filter(entry -> entry.getStatus() == JournalStatus.POSTED)
                .map(entry -> toJournalEntryView(
                        entry,
                        journalPostingRepository.findByJournalEntryIdIn(List.of(entry.getId()))
                ));
    }

    private void validateCommand(PostJournalCommand command) {
        if (command == null) {
            throw new IllegalArgumentException("Journal command must not be null");
        }
        if (command.referenceId() == null || command.referenceId().isBlank()) {
            throw new IllegalArgumentException("referenceId must not be blank");
        }
        if (command.description() == null || command.description().isBlank()) {
            throw new IllegalArgumentException("description must not be blank");
        }
        if (command.description().length() > MAX_DESCRIPTION_LENGTH) {
            throw new IllegalArgumentException(
                    "description must not exceed " + MAX_DESCRIPTION_LENGTH + " characters");
        }
        if (command.entryType() == null) {
            throw new IllegalArgumentException("entryType must not be null");
        }
        if (command.postings() == null || command.postings().size() < 2) {
            throw new IllegalArgumentException("Journal entry must contain at least 2 postings");
        }
        if (command.postings().size() > MAX_POSTINGS) {
            throw new IllegalArgumentException(
                    "Journal entry cannot exceed " + MAX_POSTINGS + " postings");
        }

        String expectedCurrency = normalizeOptionalCurrency(command.currency());

        Set<UUID> seenAccounts = new HashSet<>();
        long debitTotal = 0L;
        long creditTotal = 0L;

        for (PostingCommand posting : command.postings()) {
            if (posting == null) {
                throw new IllegalArgumentException("Posting must not be null");
            }
            if (posting.accountId() == null) {
                throw new IllegalArgumentException("Posting accountId must not be null");
            }
            if (posting.direction() == null) {
                throw new IllegalArgumentException("Posting direction must not be null");
            }
            if (posting.amountPaise() <= 0) {
                throw new IllegalArgumentException("Posting amountPaise must be strictly positive");
            }
            if (!seenAccounts.add(posting.accountId())) {
                throw new IllegalArgumentException("Duplicate accountId in journal entry: " + posting.accountId());
            }
            String postingCurrency = normalizeOptionalCurrency(posting.currency());
            if (postingCurrency != null) {
                if (expectedCurrency == null) {
                    expectedCurrency = postingCurrency;
                } else if (!expectedCurrency.equals(postingCurrency)) {
                    throw new BusinessRuleViolationException(
                            "Cross-currency journal rejected: posting currency " + postingCurrency
                                    + " does not match journal currency " + expectedCurrency
                    );
                }
            }

            if (posting.direction() == PostingDirection.DEBIT) {
                debitTotal = Math.addExact(debitTotal, posting.amountPaise());
            } else {
                creditTotal = Math.addExact(creditTotal, posting.amountPaise());
            }
        }

        if (debitTotal != creditTotal) {
            throw new UnbalancedJournalException(
                    "Journal entry is unbalanced: DEBIT=" + debitTotal + " != CREDIT=" + creditTotal
            );
        }
    }

    private long computeSignedDelta(AccountType accountType, PostingDirection direction, long amountPaise) {
        boolean increasesBalance = accountType.isDebitNormal()
                ? direction == PostingDirection.DEBIT
                : direction == PostingDirection.CREDIT;
        return increasesBalance ? amountPaise : -amountPaise;
    }

    private String normalizeCurrency(String currency) {
        if (currency == null || currency.isBlank()) {
            return "INR";
        }
        String normalized = currency.trim().toUpperCase(Locale.ROOT);
        if (normalized.length() != 3) {
            throw new IllegalArgumentException("Currency must be a 3-letter ISO code");
        }
        return normalized;
    }

    private String normalizeOptionalCurrency(String currency) {
        if (currency == null || currency.isBlank()) {
            return null;
        }
        return normalizeCurrency(currency);
    }

    private LockedAccountsResult lockAndApplyPostings(
            List<PostingCommand> postings,
            String requestedJournalCurrency,
            EntryType entryType) {
        // Canonical ascending UUID lock order prevents circular wait deadlocks under concurrency.
        List<UUID> sortedAccountIds = postings.stream()
                .map(PostingCommand::accountId)
                .distinct()
                .sorted()
                .toList();

        List<AccountEntity> lockedAccounts = accountRepository.findAllByIdInOrderByIdAsc(sortedAccountIds);
        Map<UUID, AccountEntity> accountsById = lockedAccounts.stream()
                .collect(Collectors.toMap(AccountEntity::getId, Function.identity()));

        for (UUID requestedId : sortedAccountIds) {
            if (!accountsById.containsKey(requestedId)) {
                throw new ResourceNotFoundException("Account not found: " + requestedId);
            }
        }

        String resolvedCurrency = normalizeOptionalCurrency(requestedJournalCurrency);
        for (PostingCommand posting : postings) {
            AccountEntity account = accountsById.get(posting.accountId());
            if (entryType == EntryType.PAYMENT) {
                validatePaymentAccountType(posting.direction(), account);
            }
            String accountCurrency = normalizeCurrency(account.getCurrency());
            String postingCurrency = normalizeOptionalCurrency(posting.currency());
            if (postingCurrency != null && !postingCurrency.equals(accountCurrency)) {
                throw new BusinessRuleViolationException(
                        "Cross-currency posting rejected: posting currency " + postingCurrency
                                + " does not match account " + account.getCode() + " currency " + accountCurrency
                );
            }
            if (resolvedCurrency == null) {
                resolvedCurrency = accountCurrency;
            } else if (!resolvedCurrency.equals(accountCurrency)) {
                throw new BusinessRuleViolationException(
                        "Cross-currency journal rejected: account " + account.getCode()
                                + " currency " + accountCurrency + " differs from journal currency " + resolvedCurrency
                );
            }
        }

        for (PostingCommand posting : postings) {
            AccountEntity account = accountsById.get(posting.accountId());
            long delta = computeSignedDelta(account.getAccountType(), posting.direction(), posting.amountPaise());
            long updatedBalance = Math.addExact(account.getBalancePaise(), delta);

            if (account.getAccountType() == AccountType.ASSET
                    && !account.isAllowOverdraft()
                    && updatedBalance < 0) {
                throw new InsufficientFundsException(
                        "Insufficient funds on ASSET account " + account.getCode()
                                + " (" + account.getId() + "): balance=" + account.getBalancePaise()
                                + ", delta=" + delta
                );
            }
            account.setBalancePaise(updatedBalance);
        }
        return new LockedAccountsResult(lockedAccounts, resolvedCurrency);
    }

    private void validatePaymentAccountType(PostingDirection direction, AccountEntity account) {
        AccountType type = account.getAccountType();
        boolean allowed = direction == PostingDirection.DEBIT
                ? type == AccountType.ASSET
                : type == AccountType.LIABILITY || type == AccountType.REVENUE;
        if (!allowed) {
            throw new BusinessRuleViolationException(
                    "PAYMENT " + direction + " posting cannot target " + type + " account " + account.getCode());
        }
    }

    private record LockedAccountsResult(List<AccountEntity> accounts, String currency) {
    }

    private List<JournalPostingEntity> persistPostings(
            UUID journalEntryId,
            List<PostingCommand> postings,
            String resolvedCurrency,
            Instant now) {
        List<JournalPostingEntity> entities = new ArrayList<>(postings.size());
        for (PostingCommand cmd : postings) {
            entities.add(new JournalPostingEntity(
                    journalEntryId,
                    cmd.accountId(),
                    cmd.direction(),
                    cmd.amountPaise(),
                    resolvedCurrency,
                    now
            ));
        }
        return journalPostingRepository.saveAll(entities);
    }

    private List<PostingSummary> toPostingSummaries(List<JournalPostingEntity> postings) {
        return postings.stream()
                .map(p -> new PostingSummary(p.getId(), p.getAccountId(), p.getDirection(), p.getAmountPaise()))
                .toList();
    }

    private JournalEntryResponse toJournalEntryResponse(
            JournalEntryEntity entry,
            List<JournalPostingEntity> postings) {
        return new JournalEntryResponse(
                entry.getId(),
                entry.getReferenceId(),
                entry.getDescription(),
                entry.getEntryType(),
                entry.getReversedJournalId(),
                entry.getReversalReason(),
                entry.getCreatedAt(),
                toPostingSummaries(postings)
        );
    }

    private String buildReversalReferenceId(UUID originalJournalId, String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            return "REV-" + originalJournalId;
        }
        String trimmed = idempotencyKey.trim();
        String candidate = "REV-" + trimmed;
        if (candidate.length() <= 128) {
            return candidate;
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(trimmed.getBytes(StandardCharsets.UTF_8));
            return "REV-" + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private AccountView toAccountView(AccountEntity entity) {
        return new AccountView(
                entity.getId(),
                entity.getCode(),
                entity.getName(),
                entity.getAccountType(),
                entity.getCurrency().trim(),
                entity.getBalancePaise(),
                entity.isAllowOverdraft(),
                entity.getCreatedAt()
        );
    }

    private JournalEntryView toJournalEntryView(JournalEntryEntity entry, List<JournalPostingEntity> postings) {
        long debitTotal = postings.stream()
                .filter(p -> p.getDirection() == PostingDirection.DEBIT)
                .mapToLong(JournalPostingEntity::getAmountPaise)
                .reduce(0L, Math::addExact);
        List<PostingSummary> summaries = postings.stream()
                .map(p -> new PostingSummary(p.getId(), p.getAccountId(), p.getDirection(), p.getAmountPaise()))
                .toList();
        return new JournalEntryView(
                entry.getId(),
                entry.getReferenceId(),
                entry.getDescription(),
                entry.getEntryType(),
                debitTotal,
                entry.getCreatedAt(),
                summaries,
                normalizeCurrency(entry.getCurrency())
        );
    }
}
