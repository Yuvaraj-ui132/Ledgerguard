package com.ledgerguard.reconciliation;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import com.ledgerguard.audit.AuditRecorder;
import com.ledgerguard.ledger.EntryType;
import com.ledgerguard.ledger.JournalEntryView;
import com.ledgerguard.ledger.JournalReversedEvent;
import com.ledgerguard.ledger.LedgerFacade;
import com.ledgerguard.outbox.OutboxPublisher;
import com.ledgerguard.shared.AuditHelper;
import com.ledgerguard.shared.BusinessRuleViolationException;
import com.ledgerguard.shared.ConflictException;
import com.ledgerguard.shared.LedgerGuardMetrics;
import com.ledgerguard.shared.ResourceNotFoundException;
import java.util.LinkedHashMap;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.EventListener;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
class ReconciliationEngineService implements ReconciliationFacade {

    static final int MAX_JSON_BATCH_ITEMS = 1_000;
    static final int MAX_NARRATION_LENGTH = 2_000;

    private static final BigDecimal CONFIDENCE_EXACT = new BigDecimal("1.0000");
    private static final BigDecimal CONFIDENCE_FEE_ADJUSTED = new BigDecimal("0.9500");
    private static final BigDecimal CONFIDENCE_FUZZY = new BigDecimal("0.8500");

    private final SettlementBatchRepository batchRepository;
    private final SettlementItemRepository itemRepository;
    private final ReconciliationBreakRepository breakRepository;
    private final SettlementCsvParser csvParser;
    private final LedgerFacade ledgerFacade;
    private final OutboxPublisher outboxPublisher;
    private final AuditRecorder auditRecorder;
    private final AuditHelper auditHelper;
    private final ObjectMapper objectMapper;
    private final ReconciliationProperties properties;
    private final LedgerGuardMetrics metrics;

    ReconciliationEngineService(
            SettlementBatchRepository batchRepository,
            SettlementItemRepository itemRepository,
            ReconciliationBreakRepository breakRepository,
            SettlementCsvParser csvParser,
            LedgerFacade ledgerFacade,
            OutboxPublisher outboxPublisher,
            AuditHelper auditHelper,
            ObjectMapper objectMapper,
            ReconciliationProperties properties) {
        this(batchRepository, itemRepository, breakRepository, csvParser, ledgerFacade,
                outboxPublisher, null, auditHelper, objectMapper, properties, null);
    }

    @Autowired
    ReconciliationEngineService(
            SettlementBatchRepository batchRepository,
            SettlementItemRepository itemRepository,
            ReconciliationBreakRepository breakRepository,
            SettlementCsvParser csvParser,
            LedgerFacade ledgerFacade,
            OutboxPublisher outboxPublisher,
            AuditRecorder auditRecorder,
            AuditHelper auditHelper,
            ObjectMapper objectMapper,
            ReconciliationProperties properties,
            @Autowired(required = false) LedgerGuardMetrics metrics) {
        this.batchRepository = batchRepository;
        this.itemRepository = itemRepository;
        this.breakRepository = breakRepository;
        this.csvParser = csvParser;
        this.ledgerFacade = ledgerFacade;
        this.outboxPublisher = outboxPublisher;
        this.auditRecorder = auditRecorder;
        this.auditHelper = auditHelper;
        this.objectMapper = objectMapper;
        this.properties = properties;
        this.metrics = metrics;
    }

    @Override
    @Transactional
    public ReconciliationBatchSummary processCsvBatch(
            String batchReference,
            String sourceProvider,
            byte[] csvContent,
            String uploadedBy) {
        String fileSha256 = sha256Hex(csvContent);
        List<SettlementBatchItemInput> items = csvParser.parse(csvContent);
        return processBatch(batchReference, sourceProvider, fileSha256, items, uploadedBy);
    }

    @Override
    @Transactional
    public ReconciliationBatchSummary processJsonBatch(
            String batchReference,
            String sourceProvider,
            String payloadSha256,
            List<SettlementBatchItemInput> items,
            String uploadedBy) {
        if (items != null && items.size() > MAX_JSON_BATCH_ITEMS) {
            throw new IllegalArgumentException(
                    "JSON settlement batch cannot exceed " + MAX_JSON_BATCH_ITEMS + " items: " + items.size());
        }
        String resolvedSha = (payloadSha256 != null && !payloadSha256.isBlank())
                ? payloadSha256.trim()
                : computeJsonBatchSha256(items);
        return processBatch(batchReference, sourceProvider, resolvedSha, items, uploadedBy);
    }

    @Override
    @Transactional(readOnly = true)
    public ReconciliationBatchSummary getBatch(UUID batchId) {
        SettlementBatchEntity batch = batchRepository.findById(batchId)
                .orElseThrow(() -> new ResourceNotFoundException("Settlement batch not found: " + batchId));
        List<SettlementItemEntity> items = itemRepository.findByBatchIdOrderByRowNumberAsc(batchId);
        List<ReconciliationBreakEntity> breaks = breakRepository.findByBatchIdOrderByCreatedAtAsc(batchId);
        return toBatchSummary(batch, items, breaks);
    }

    @Override
    @Transactional(readOnly = true)
    public Page<SettlementBatchResponse> listBatches(int page, int size) {
        Pageable pageable = clampedPageable(page, size);
        return batchRepository.findAll(pageable).map(SettlementBatchResponse::from);
    }

    @Override
    @Transactional(readOnly = true)
    public List<ReconciliationBreakView> listBreaks(BreakStatus status) {
        List<ReconciliationBreakEntity> breaks = (status != null)
                ? breakRepository.findByStatusOrderByCreatedAtAsc(status)
                : breakRepository.findAllByOrderByCreatedAtAsc();
        return mapBreaksWithLookups(breaks);
    }

    @Override
    @Transactional(readOnly = true)
    public Page<ReconciliationBreakView> listBreaks(UUID batchId, String status, int page, int size) {
        Pageable pageable = clampedPageable(page, size);
        BreakStatus parsedStatus = parseBreakStatus(status);

        Page<ReconciliationBreakEntity> breaksPage;
        if (batchId != null && parsedStatus != null) {
            breaksPage = breakRepository.findByBatchIdAndStatus(batchId, parsedStatus, pageable);
        } else if (batchId != null) {
            breaksPage = breakRepository.findByBatchId(batchId, pageable);
        } else if (parsedStatus != null) {
            breaksPage = breakRepository.findByStatus(parsedStatus, pageable);
        } else {
            breaksPage = breakRepository.findAll(pageable);
        }

        if (breaksPage.isEmpty()) {
            return Page.empty(pageable);
        }

        List<ReconciliationBreakView> mapped = mapBreaksWithLookups(breaksPage.getContent());
        Map<UUID, ReconciliationBreakView> viewsById = mapped.stream()
                .collect(Collectors.toMap(ReconciliationBreakView::id, Function.identity()));
        return breaksPage.map(b -> viewsById.get(b.getId()));
    }

    private List<ReconciliationBreakView> mapBreaksWithLookups(List<ReconciliationBreakEntity> breaks) {
        if (breaks.isEmpty()) {
            return List.of();
        }
        Set<UUID> itemIds = breaks.stream()
                .map(ReconciliationBreakEntity::getSettlementItemId)
                .collect(Collectors.toSet());
        Set<UUID> batchIds = breaks.stream()
                .map(ReconciliationBreakEntity::getBatchId)
                .collect(Collectors.toSet());
        Map<UUID, SettlementItemEntity> itemsById = itemRepository.findByIdIn(itemIds).stream()
                .collect(Collectors.toMap(SettlementItemEntity::getId, Function.identity()));
        Map<UUID, String> providersByBatchId = batchRepository.findAllById(batchIds).stream()
                .collect(Collectors.toMap(SettlementBatchEntity::getId, SettlementBatchEntity::getSourceProvider));
        return breaks.stream()
                .map(b -> toBreakView(
                        b,
                        itemsById.get(b.getSettlementItemId()),
                        providersByBatchId.getOrDefault(b.getBatchId(), "UNKNOWN")))
                .toList();
    }

    private static Pageable clampedPageable(int page, int size) {
        int safePage = Math.max(0, page);
        int safeSize = Math.min(100, Math.max(1, size));
        return PageRequest.of(safePage, safeSize, Sort.by(Sort.Direction.DESC, "createdAt"));
    }

    private static BreakStatus parseBreakStatus(String rawStatus) {
        if (rawStatus == null || rawStatus.isBlank()) {
            return null;
        }
        try {
            return BreakStatus.valueOf(rawStatus.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Invalid reconciliation break status: " + rawStatus);
        }
    }

    @Override
    @Transactional(readOnly = true)
    public ReconciliationBreakView getBreak(UUID breakId) {
        return findBreakById(breakId)
                .orElseThrow(() -> new ResourceNotFoundException("Reconciliation break not found: " + breakId));
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<ReconciliationBreakView> findBreakById(UUID breakId) {
        if (breakId == null) {
            return Optional.empty();
        }
        return breakRepository.findById(breakId).map(brk -> {
            SettlementItemEntity item = itemRepository.findById(brk.getSettlementItemId())
                    .orElseThrow(() -> new ResourceNotFoundException(
                            "Settlement item not found: " + brk.getSettlementItemId()));
            String sourceProvider = batchRepository.findById(brk.getBatchId())
                    .map(SettlementBatchEntity::getSourceProvider)
                    .orElse("UNKNOWN");
            return toBreakView(brk, item, sourceProvider);
        });
    }

    @Override
    @Transactional
    public void transitionBreakStatus(UUID breakId, BreakStatus expectedCurrentStatus, BreakStatus newStatus) {
        if (breakId == null || expectedCurrentStatus == null || newStatus == null) {
            throw new IllegalArgumentException("breakId, expectedCurrentStatus, and newStatus must not be null");
        }
        ReconciliationBreakEntity brk = breakRepository.findByIdForUpdate(breakId)
                .orElseThrow(() -> new ResourceNotFoundException("Reconciliation break not found: " + breakId));

        if (brk.getStatus() != expectedCurrentStatus) {
            throw new ConflictException("Break " + breakId + " is in status " + brk.getStatus()
                    + ", expected " + expectedCurrentStatus);
        }
        if (!isValidTransition(expectedCurrentStatus, newStatus)) {
            throw new ConflictException("Invalid break status transition: "
                    + expectedCurrentStatus + " -> " + newStatus);
        }

        brk.setStatus(newStatus);
        if (newStatus == BreakStatus.RESOLVED || newStatus == BreakStatus.DISMISSED) {
            brk.setResolvedAt(auditHelper.now());
        } else {
            brk.setResolvedAt(null);
        }
        breakRepository.save(brk);
    }

    @Override
    @Transactional(readOnly = true)
    public boolean hasSettledOrPendingDuplicate(UUID currentBreakId, String sourceProvider, String externalReference) {
        if (sourceProvider == null || sourceProvider.isBlank()
                || externalReference == null || externalReference.isBlank()) {
            return false;
        }
        String canonicalProvider = canonicalProviderForDuplicate(sourceProvider);
        if (itemRepository.existsMatchedSettlementForProviderReference(canonicalProvider, externalReference)) {
            return true;
        }
        UUID excludeId = currentBreakId != null ? currentBreakId : new UUID(0L, 0L);
        return breakRepository.existsSiblingBreakForProviderReferenceInStatus(
                canonicalProvider,
                externalReference,
                List.of(BreakStatus.PENDING_APPROVAL, BreakStatus.RESOLVED),
                excludeId);
    }

    @EventListener
    @Transactional
    void onJournalReversed(JournalReversedEvent event) {
        if (event == null || event.reversedJournalId() == null) {
            return;
        }
        reopenSettlementForReversedJournal(
                event.reversedJournalId(),
                event.originalReferenceId(),
                event.reversalReason());
    }

    @Override
    @Transactional
    public int reopenSettlementForReversedJournal(
            UUID reversedJournalId,
            String referenceId,
            String reversalReason) {
        if (reversedJournalId == null) {
            throw new IllegalArgumentException("reversedJournalId must not be null");
        }
        String normalizedRef = (referenceId != null && !referenceId.isBlank()) ? referenceId.trim() : null;
        List<SettlementItemEntity> matchedItems =
                itemRepository.findMatchedItemsForReversedJournal(reversedJournalId, normalizedRef);
        if (matchedItems.isEmpty()) {
            return 0;
        }

        Instant now = auditHelper.now();
        String safeReason = (reversalReason != null && !reversalReason.isBlank())
                ? reversalReason.trim()
                : "Original payment journal reversed";
        int reopenedCount = 0;
        Map<UUID, int[]> batchCounterDeltas = new TreeMap<>();

        for (SettlementItemEntity item : matchedItems) {
            if (!reversedJournalId.equals(item.getMatchedJournalEntryId())) {
                continue;
            }
            MatchStatus previousStatus = item.getMatchStatus();
            item.setMatchStatus(MatchStatus.BREAK);
            item.setMatchedJournalEntryId(null);
            item.setMatchConfidence(BigDecimal.ZERO.setScale(4));
            item.setMatchNotes("Reopened: matched journal "
                    + (normalizedRef != null ? normalizedRef : reversedJournalId)
                    + " was reversed (" + safeReason + ")");
            itemRepository.save(item);

            int[] deltas = batchCounterDeltas.computeIfAbsent(item.getBatchId(), ignored -> new int[4]);
            if (previousStatus == MatchStatus.MATCHED_EXACT) {
                deltas[0]++;
            } else if (previousStatus == MatchStatus.MATCHED_FEE_ADJUSTED) {
                deltas[1]++;
            } else if (previousStatus == MatchStatus.MATCHED_FUZZY_WINDOW) {
                deltas[2]++;
            }

            Optional<ReconciliationBreakEntity> existingBreakOpt = breakRepository.findBySettlementItemId(item.getId());
            ReconciliationBreakEntity savedBreak;
            if (existingBreakOpt.isPresent()) {
                ReconciliationBreakEntity existingBreak = existingBreakOpt.get();
                if (existingBreak.getStatus() == BreakStatus.OPEN) {
                    continue;
                }
                existingBreak.setCandidateJournalEntryId(reversedJournalId);
                existingBreak.setBreakReason(BreakReason.MISSING_INTERNAL_ENTRY);
                existingBreak.setVariancePaise(item.getSettledAmountPaise());
                existingBreak.setStatus(BreakStatus.OPEN);
                existingBreak.setResolvedAt(null);
                savedBreak = breakRepository.save(existingBreak);
                deltas[3]++;
            } else {
                savedBreak = breakRepository.save(new ReconciliationBreakEntity(
                        item.getBatchId(),
                        item.getId(),
                        reversedJournalId,
                        BreakReason.MISSING_INTERNAL_ENTRY,
                        item.getSettledAmountPaise(),
                        now
                ));
                deltas[3]++;
            }

            Map<String, Object> auditPayload = new LinkedHashMap<>();
            auditPayload.put("breakId", savedBreak.getId());
            auditPayload.put("settlementItemId", item.getId());
            auditPayload.put("batchId", item.getBatchId());
            auditPayload.put("reversedJournalId", reversedJournalId);
            auditPayload.put("externalReference", item.getExternalReference());
            auditPayload.put("reversalReason", safeReason);
            auditPayload.put("newStatus", BreakStatus.OPEN.name());
            auditRecorder.recordEvent(
                    "RECONCILIATION_BREAK_REOPENED",
                    "RECONCILIATION_BREAK",
                    savedBreak.getId(),
                    auditPayload);
            reopenedCount++;
        }

        for (Map.Entry<UUID, int[]> entry : batchCounterDeltas.entrySet()) {
            int[] d = entry.getValue();
            if (d[0] > 0 || d[1] > 0 || d[2] > 0 || d[3] > 0) {
                batchRepository.applyReopenCounters(entry.getKey(), d[0], d[1], d[2], d[3]);
            }
        }
        return reopenedCount;
    }

    @Override
    @Transactional
    public boolean reopenBreakFromReversedAdjustment(
            UUID breakId,
            UUID reversedJournalId,
            UUID reversalJournalId,
            String reversalReason) {
        if (breakId == null || reversedJournalId == null) {
            throw new IllegalArgumentException("breakId and reversedJournalId must not be null");
        }
        ReconciliationBreakEntity brk = breakRepository.findByIdForUpdate(breakId)
                .orElseThrow(() -> new ResourceNotFoundException("Reconciliation break not found: " + breakId));
        if (brk.getStatus() == BreakStatus.OPEN) {
            return false;
        }
        if (brk.getStatus() != BreakStatus.RESOLVED) {
            throw new ConflictException(
                    "Only RESOLVED breaks can be reopened from a reversed adjustment; break "
                            + breakId + " is " + brk.getStatus());
        }

        String safeReason = (reversalReason != null && !reversalReason.isBlank())
                ? reversalReason.trim()
                : "Approved adjustment journal reversed";
        SettlementItemEntity item = itemRepository.findById(brk.getSettlementItemId()).orElse(null);
        if (item != null) {
            item.setMatchNotes("Reopened: adjustment journal " + reversedJournalId
                    + " was reversed (" + safeReason + ")");
            itemRepository.save(item);
        }

        brk.setStatus(BreakStatus.OPEN);
        brk.setResolvedAt(null);
        breakRepository.save(brk);

        Map<String, Object> auditPayload = new LinkedHashMap<>();
        auditPayload.put("breakId", brk.getId());
        auditPayload.put("settlementItemId", brk.getSettlementItemId());
        auditPayload.put("batchId", brk.getBatchId());
        auditPayload.put("reversedJournalId", reversedJournalId);
        auditPayload.put("reversalJournalId", reversalJournalId);
        auditPayload.put("externalReference", item != null ? item.getExternalReference() : null);
        auditPayload.put("reversalReason", safeReason);
        auditPayload.put("newStatus", BreakStatus.OPEN.name());
        auditRecorder.recordEvent(
                "RECONCILIATION_BREAK_REOPENED",
                "RECONCILIATION_BREAK",
                brk.getId(),
                auditPayload);
        return true;
    }

    @Override
    @Transactional
    public ReconciliationBreakView dismissDuplicateBreak(UUID breakId) {
        if (breakId == null) {
            throw new IllegalArgumentException("breakId must not be null");
        }
        ReconciliationBreakEntity brk = breakRepository.findByIdForUpdate(breakId)
                .orElseThrow(() -> new ResourceNotFoundException("Reconciliation break not found: " + breakId));

        if (brk.getBreakReason() != BreakReason.DUPLICATE_SETTLEMENT) {
            throw new BusinessRuleViolationException(
                    "Only DUPLICATE_SETTLEMENT breaks can be dismissed via dismiss-duplicate");
        }
        BreakStatus previousStatus = brk.getStatus();
        if (previousStatus == BreakStatus.RESOLVED || previousStatus == BreakStatus.DISMISSED) {
            throw new ConflictException(
                    "Reconciliation break " + breakId + " is already in terminal status " + previousStatus);
        }

        Instant resolvedAt = auditHelper.now();
        brk.setStatus(BreakStatus.DISMISSED);
        brk.setResolvedAt(resolvedAt);
        ReconciliationBreakEntity saved = breakRepository.save(brk);

        SettlementItemEntity item = itemRepository.findById(saved.getSettlementItemId())
                .orElseThrow(() -> new ResourceNotFoundException(
                        "Settlement item not found for break: " + saved.getSettlementItemId()));
        SettlementBatchEntity batch = batchRepository.findById(saved.getBatchId())
                .orElseThrow(() -> new ResourceNotFoundException(
                        "Settlement batch not found for break: " + saved.getBatchId()));

        Map<String, Object> auditPayload = new LinkedHashMap<>();
        auditPayload.put("breakId", saved.getId());
        auditPayload.put("batchId", saved.getBatchId());
        auditPayload.put("sourceProvider", batch.getSourceProvider());
        auditPayload.put("externalReference", item.getExternalReference());
        auditPayload.put("breakReason", saved.getBreakReason().name());
        auditPayload.put("previousStatus", previousStatus.name());
        auditPayload.put("newStatus", BreakStatus.DISMISSED.name());
        auditPayload.put("dismissedBy", auditHelper.currentActor());
        auditRecorder.recordEvent(
                "RECONCILIATION_BREAK_DISMISSED",
                "RECONCILIATION_BREAK",
                saved.getId(),
                auditPayload);

        return toBreakView(saved, item, batch.getSourceProvider());
    }

    private String normalizeAndValidateProvider(String rawProvider) {
        if (rawProvider == null || rawProvider.isBlank()) {
            throw new IllegalArgumentException("sourceProvider must not be blank");
        }
        String normalized = rawProvider.trim().toUpperCase(Locale.ROOT);
        Set<String> allowed = properties.getAllowedProviders().stream()
                .filter(p -> p != null && !p.isBlank())
                .map(p -> p.trim().toUpperCase(Locale.ROOT))
                .collect(Collectors.toSet());
        if (!allowed.contains(normalized)) {
            throw new BusinessRuleViolationException(
                    "Unsupported settlement sourceProvider '" + rawProvider.trim()
                            + "'; allowed providers: " + allowed.stream().sorted().toList());
        }
        return normalized;
    }

    private boolean isValidTransition(BreakStatus from, BreakStatus to) {
        return switch (from) {
            case OPEN -> to == BreakStatus.AI_TRIAGED || to == BreakStatus.DISMISSED;
            case AI_TRIAGED -> to == BreakStatus.PENDING_APPROVAL || to == BreakStatus.DISMISSED;
            case PENDING_APPROVAL ->
                to == BreakStatus.RESOLVED || to == BreakStatus.AI_TRIAGED || to == BreakStatus.DISMISSED;
            case RESOLVED, DISMISSED -> false;
        };
    }

    private ReconciliationBatchSummary processBatch(
            String batchReference,
            String sourceProvider,
            String fileSha256,
            List<SettlementBatchItemInput> rawInputs,
            String uploadedBy) {
        if (batchReference == null || batchReference.isBlank()) {
            throw new IllegalArgumentException("batchReference must not be blank");
        }
        if (sourceProvider == null || sourceProvider.isBlank()) {
            throw new IllegalArgumentException("sourceProvider must not be blank");
        }
        if (rawInputs == null || rawInputs.isEmpty()) {
            throw new IllegalArgumentException("Settlement batch must contain at least one item");
        }

        String normalizedBatchRef = batchReference.trim();
        String normalizedProvider = normalizeAndValidateProvider(sourceProvider);

        for (int i = 0; i < rawInputs.size(); i++) {
            validateItemInput(rawInputs.get(i), i + 1);
        }

        if (batchRepository.existsByFileSha256(fileSha256)) {
            throw new ConflictException("Duplicate settlement file detected (sha256=" + fileSha256 + ")");
        }
        if (batchRepository.existsByBatchReference(normalizedBatchRef)) {
            throw new ConflictException("Settlement batch reference already exists: " + normalizedBatchRef);
        }

        Instant now = auditHelper.now();
        String actor = (uploadedBy != null && !uploadedBy.isBlank())
                ? uploadedBy.trim()
                : auditHelper.currentActor();

        SettlementBatchEntity batch = batchRepository.save(new SettlementBatchEntity(
                normalizedBatchRef,
                normalizedProvider,
                fileSha256,
                rawInputs.size(),
                actor,
                now));

        List<SettlementItemEntity> items = new ArrayList<>(rawInputs.size());
        Instant minSettledAt = rawInputs.get(0).settledAt();
        Instant maxSettledAt = rawInputs.get(0).settledAt();

        for (int i = 0; i < rawInputs.size(); i++) {
            SettlementBatchItemInput input = rawInputs.get(i);
            validateItemInput(input, i + 1);
            if (input.settledAt().isBefore(minSettledAt)) {
                minSettledAt = input.settledAt();
            }
            if (input.settledAt().isAfter(maxSettledAt)) {
                maxSettledAt = input.settledAt();
            }
            String currency = (input.currency() == null || input.currency().isBlank())
                    ? "INR"
                    : input.currency().trim().toUpperCase(Locale.ROOT);
            items.add(new SettlementItemEntity(
                    batch.getId(),
                    i + 1,
                    input.externalReference().trim(),
                    input.settledAmountPaise(),
                    input.reportedFeePaise(),
                    currency,
                    input.settledAt(),
                    input.rawNarration().trim()));
        }
        items = itemRepository.saveAll(items);

        Instant searchFrom = minSettledAt.minus(properties.getSearchWindowHours(), ChronoUnit.HOURS);
        Instant searchTo = maxSettledAt.plus(properties.getSearchWindowHours(), ChronoUnit.HOURS);
        List<JournalEntryView> candidates = ledgerFacade.findEntriesForReconciliation(
                EntryType.PAYMENT,
                searchFrom,
                searchTo);

        Map<String, JournalEntryView> candidatesByRef = new HashMap<>();
        for (JournalEntryView candidate : candidates) {
            candidatesByRef.put(normalizeRef(candidate.referenceId()), candidate);
        }

        Set<UUID> claimedJournalIds = new HashSet<>(itemRepository.findAllClaimedJournalEntryIds());
        Set<String> previouslyMatchedRefs = new HashSet<>(itemRepository.findAllPreviouslyMatchedExternalReferences());
        Set<String> activeOrResolvedProviderRefKeys = breakRepository.findProviderReferenceKeysByBreakStatusIn(
                        List.of(BreakStatus.OPEN, BreakStatus.AI_TRIAGED, BreakStatus.PENDING_APPROVAL,
                                BreakStatus.RESOLVED))
                .stream()
                .map(this::canonicalizeProviderRefKey)
                .collect(Collectors.toCollection(HashSet::new));

        int exactCount = runPass1ExactMatch(items, candidatesByRef, claimedJournalIds, previouslyMatchedRefs);
        int feeAdjustedCount = runPass2FeeAdjustedMatch(items, candidatesByRef, claimedJournalIds,
                previouslyMatchedRefs);
        int fuzzyCount = runPass3FuzzyNarrationMatch(items, candidates, claimedJournalIds, previouslyMatchedRefs);
        List<ReconciliationBreakEntity> breaks = classifyResidualBreaks(
                batch.getId(),
                normalizedProvider,
                items,
                candidates,
                candidatesByRef,
                claimedJournalIds,
                previouslyMatchedRefs,
                activeOrResolvedProviderRefKeys,
                now);

        itemRepository.saveAll(items);
        if (!breaks.isEmpty()) {
            breaks = breakRepository.saveAll(breaks);
            if (metrics != null) {
                for (ReconciliationBreakEntity brk : breaks) {
                    metrics.recordReconciliationBreak(brk.getBreakReason().name());
                }
            }
        }

        batch.setMatchedExactCount(exactCount);
        batch.setMatchedFeeAdjustedCount(feeAdjustedCount);
        batch.setMatchedFuzzyCount(fuzzyCount);
        batch.setBreakCount(breaks.size());
        batch.setStatus(BatchStatus.COMPLETED);
        batch.setCompletedAt(auditHelper.now());
        batchRepository.save(batch);

        ReconciliationBatchSummary summary = toBatchSummary(batch, items, breaks);
        BatchCompletedOutboxEvent outboxPayload = new BatchCompletedOutboxEvent(
                batch.getId(),
                batch.getBatchReference(),
                batch.getSourceProvider(),
                batch.getFileSha256(),
                batch.getStatus(),
                batch.getTotalRows(),
                exactCount,
                feeAdjustedCount,
                fuzzyCount,
                breaks.size(),
                actor,
                batch.getCreatedAt(),
                batch.getCompletedAt());
        outboxPublisher.enqueue("RECONCILIATION_BATCH", batch.getId(), "ReconciliationBatchCompleted", outboxPayload);
        if (auditRecorder != null) {
            auditRecorder.recordEvent(
                    "RECONCILIATION_BATCH_UPLOADED",
                    "RECONCILIATION_BATCH",
                    batch.getId(),
                    new BatchAuditPayload(
                            batch.getBatchReference(),
                            batch.getSourceProvider(),
                            batch.getFileSha256(),
                            batch.getTotalRows(),
                            exactCount,
                            feeAdjustedCount,
                            fuzzyCount,
                            breaks.size(),
                            actor));
        }
        return summary;
    }

    private record BatchCompletedOutboxEvent(
            UUID batchId,
            String batchReference,
            String sourceProvider,
            String fileSha256,
            BatchStatus status,
            int totalRows,
            int matchedExactCount,
            int matchedFeeAdjustedCount,
            int matchedFuzzyCount,
            int breakCount,
            String uploadedBy,
            Instant createdAt,
            Instant completedAt) {
    }

    private record BatchAuditPayload(
            String batchReference,
            String sourceProvider,
            String fileSha256,
            int totalRows,
            int matchedExactCount,
            int matchedFeeAdjustedCount,
            int matchedFuzzyCount,
            int breakCount,
            String uploadedBy) {
    }

    private int runPass1ExactMatch(
            List<SettlementItemEntity> items,
            Map<String, JournalEntryView> candidatesByRef,
            Set<UUID> claimedJournalIds,
            Set<String> matchedRefs) {
        int matched = 0;
        for (SettlementItemEntity item : items) {
            if (item.getMatchStatus() != MatchStatus.UNMATCHED) {
                continue;
            }
            String normRef = normalizeRef(item.getExternalReference());
            JournalEntryView candidate = candidatesByRef.get(normRef);
            if (candidate == null
                    || claimedJournalIds.contains(candidate.id())
                    || !currencyMatches(item.getCurrency(), candidate.currency())) {
                continue;
            }
            if (item.getSettledAmountPaise() == candidate.totalAmountPaise()) {
                item.setMatchStatus(MatchStatus.MATCHED_EXACT);
                item.setMatchedJournalEntryId(candidate.id());
                item.setMatchConfidence(CONFIDENCE_EXACT);
                item.setMatchNotes("Pass 1 exact match on referenceId and settledAmountPaise");
                claimedJournalIds.add(candidate.id());
                matchedRefs.add(normRef);
                matched++;
            }
        }
        return matched;
    }

    private int runPass2FeeAdjustedMatch(
            List<SettlementItemEntity> items,
            Map<String, JournalEntryView> candidatesByRef,
            Set<UUID> claimedJournalIds,
            Set<String> matchedRefs) {
        int matched = 0;
        for (SettlementItemEntity item : items) {
            if (item.getMatchStatus() != MatchStatus.UNMATCHED) {
                continue;
            }
            String normRef = normalizeRef(item.getExternalReference());
            JournalEntryView candidate = candidatesByRef.get(normRef);
            if (candidate == null
                    || claimedJournalIds.contains(candidate.id())
                    || !currencyMatches(item.getCurrency(), candidate.currency())) {
                continue;
            }
            long gross = candidate.totalAmountPaise();
            long settled = item.getSettledAmountPaise();
            if (isWithinFeeTolerance(gross, settled)) {
                long shortfall = gross - settled;
                long maxAllowed = maxFeeTolerancePaise(gross);
                item.setMatchStatus(MatchStatus.MATCHED_FEE_ADJUSTED);
                item.setMatchedJournalEntryId(candidate.id());
                item.setMatchConfidence(CONFIDENCE_FEE_ADJUSTED);
                item.setMatchNotes("Pass 2 fee-adjusted match: feeVariancePaise=" + shortfall
                        + ", maxAllowedPaise=" + maxAllowed);
                claimedJournalIds.add(candidate.id());
                matchedRefs.add(normRef);
                matched++;
            }
        }
        return matched;
    }

    private int runPass3FuzzyNarrationMatch(
            List<SettlementItemEntity> items,
            List<JournalEntryView> candidates,
            Set<UUID> claimedJournalIds,
            Set<String> matchedRefs) {
        int matched = 0;
        Duration maxDelta = Duration.ofHours(properties.getFuzzyWindowHours());
        List<JournalEntryView> sortedCandidates = candidates.stream()
                .sorted(Comparator.comparingInt((JournalEntryView c) -> c.referenceId().length()).reversed())
                .toList();

        for (SettlementItemEntity item : items) {
            if (item.getMatchStatus() != MatchStatus.UNMATCHED) {
                continue;
            }
            JournalEntryView bestCandidate = findNarrationCandidate(
                    item,
                    sortedCandidates,
                    claimedJournalIds,
                    maxDelta);
            if (bestCandidate != null) {
                long hoursDelta = Duration.between(bestCandidate.createdAt(), item.getSettledAt()).abs().toHours();
                item.setMatchStatus(MatchStatus.MATCHED_FUZZY_WINDOW);
                item.setMatchedJournalEntryId(bestCandidate.id());
                item.setMatchConfidence(CONFIDENCE_FUZZY);
                item.setMatchNotes("Pass 3 fuzzy narration match against referenceId=" + bestCandidate.referenceId()
                        + ", timeDeltaHours=" + hoursDelta);
                claimedJournalIds.add(bestCandidate.id());
                matchedRefs.add(normalizeRef(item.getExternalReference()));
                matchedRefs.add(normalizeRef(bestCandidate.referenceId()));
                matched++;
            }
        }
        return matched;
    }

    private JournalEntryView findNarrationCandidate(
            SettlementItemEntity item,
            List<JournalEntryView> sortedCandidates,
            Set<UUID> claimedJournalIds,
            Duration maxDelta) {
        for (JournalEntryView candidate : sortedCandidates) {
            if (claimedJournalIds.contains(candidate.id())) {
                continue;
            }
            if (!currencyMatches(item.getCurrency(), candidate.currency())) {
                continue;
            }
            if (!narrationContainsReference(item.getRawNarration(), candidate.referenceId())) {
                continue;
            }
            Duration delta = Duration.between(candidate.createdAt(), item.getSettledAt()).abs();
            if (delta.compareTo(maxDelta) > 0) {
                continue;
            }
            long gross = candidate.totalAmountPaise();
            long settled = item.getSettledAmountPaise();
            if (settled == gross) {
                return candidate;
            }
        }
        return null;
    }

    private List<ReconciliationBreakEntity> classifyResidualBreaks(
            UUID batchId,
            String sourceProvider,
            List<SettlementItemEntity> items,
            List<JournalEntryView> candidates,
            Map<String, JournalEntryView> candidatesByRef,
            Set<UUID> claimedJournalIds,
            Set<String> matchedRefs,
            Set<String> activeOrResolvedProviderRefKeys,
            Instant now) {
        List<ReconciliationBreakEntity> breaks = new ArrayList<>();
        Duration maxDelta = Duration.ofHours(properties.getFuzzyWindowHours());

        for (SettlementItemEntity item : items) {
            if (item.getMatchStatus() != MatchStatus.UNMATCHED) {
                continue;
            }
            item.setMatchStatus(MatchStatus.BREAK);

            String normExtRef = normalizeRef(item.getExternalReference());
            String providerRefKey = normalizeProviderRefKey(sourceProvider, item.getExternalReference());
            boolean duplicateProviderBreak = !activeOrResolvedProviderRefKeys.add(providerRefKey);
            JournalEntryView candidate = locateAnyCandidate(item, candidates, candidatesByRef);

            BreakReason reason;
            UUID candidateId = candidate != null ? candidate.id() : null;
            long variancePaise = candidate != null
                    ? item.getSettledAmountPaise() - candidate.totalAmountPaise()
                    : item.getSettledAmountPaise();

            if (matchedRefs.contains(normExtRef)
                    || duplicateProviderBreak
                    || (candidate != null && claimedJournalIds.contains(candidate.id()))) {
                reason = BreakReason.DUPLICATE_SETTLEMENT;
                item.setMatchNotes("Break: duplicate/already-settled reference for provider or journal entry");
            } else if (candidate != null) {
                boolean amountAcceptable = item.getSettledAmountPaise() == candidate.totalAmountPaise()
                        || isWithinFeeTolerance(candidate.totalAmountPaise(), item.getSettledAmountPaise());
                Duration delta = Duration.between(candidate.createdAt(), item.getSettledAt()).abs();
                if (amountAcceptable && delta.compareTo(maxDelta) > 0) {
                    reason = BreakReason.TIMESTAMP_OUT_OF_WINDOW;
                    item.setMatchNotes("Break: timestamp delta " + delta.toHours() + "h exceeds "
                            + properties.getFuzzyWindowHours() + "h window");
                } else {
                    reason = BreakReason.AMOUNT_MISMATCH_BEYOND_TOLERANCE;
                    item.setMatchNotes("Break: variancePaise=" + variancePaise + " exceeds fee tolerance");
                }
            } else {
                reason = BreakReason.MISSING_INTERNAL_ENTRY;
                item.setMatchNotes("Break: no matching internal PAYMENT journal entry found");
            }

            breaks.add(new ReconciliationBreakEntity(
                    batchId,
                    item.getId(),
                    candidateId,
                    reason,
                    variancePaise,
                    now));
        }
        return breaks;
    }

    private JournalEntryView locateAnyCandidate(
            SettlementItemEntity item,
            List<JournalEntryView> candidates,
            Map<String, JournalEntryView> candidatesByRef) {
        String normExtRef = normalizeRef(item.getExternalReference());
        JournalEntryView exact = candidatesByRef.get(normExtRef);
        if (exact != null && currencyMatches(item.getCurrency(), exact.currency())) {
            return exact;
        }
        Optional<JournalEntryView> outsideWindow = ledgerFacade.findEntryByReferenceId(item.getExternalReference())
                .filter(candidate -> currencyMatches(item.getCurrency(), candidate.currency()));
        if (outsideWindow.isPresent()) {
            return outsideWindow.get();
        }
        for (JournalEntryView candidate : candidates) {
            if (currencyMatches(item.getCurrency(), candidate.currency())
                    && narrationContainsReference(item.getRawNarration(), candidate.referenceId())) {
                return candidate;
            }
        }
        return null;
    }

    private boolean currencyMatches(String itemCurrency, String candidateCurrency) {
        String left = (itemCurrency == null || itemCurrency.isBlank())
                ? "INR"
                : itemCurrency.trim().toUpperCase(Locale.ROOT);
        String right = (candidateCurrency == null || candidateCurrency.isBlank())
                ? "INR"
                : candidateCurrency.trim().toUpperCase(Locale.ROOT);
        return left.equals(right);
    }

    private boolean isWithinFeeTolerance(long grossAmountPaise, long settledAmountPaise) {
        if (settledAmountPaise <= 0 || settledAmountPaise >= grossAmountPaise) {
            return false;
        }
        long shortfall = grossAmountPaise - settledAmountPaise;
        return shortfall <= maxFeeTolerancePaise(grossAmountPaise);
    }

    private long maxFeeTolerancePaise(long grossAmountPaise) {
        return (grossAmountPaise * properties.getFeeToleranceBps()) / 10_000L + properties.getFeeBufferPaise();
    }

    private boolean narrationContainsReference(String rawNarration, String referenceId) {
        if (rawNarration == null || referenceId == null || referenceId.isBlank()) {
            return false;
        }
        String upperRef = referenceId.trim().toUpperCase(Locale.ROOT);
        String[] tokens = rawNarration.toUpperCase(Locale.ROOT).split("[^A-Z0-9_-]+");
        for (String token : tokens) {
            if (token.equals(upperRef)) {
                return true;
            }
        }
        return false;
    }

    private String normalizeRef(String reference) {
        return reference.trim().toLowerCase(Locale.ROOT);
    }

    private String normalizeProviderRefKey(String sourceProvider, String externalReference) {
        return canonicalProviderForDuplicate(sourceProvider).toLowerCase(Locale.ROOT)
                + "|" + normalizeRef(externalReference);
    }

    private String canonicalizeProviderRefKey(String rawKey) {
        if (rawKey == null || rawKey.isBlank()) {
            return "";
        }
        int sep = rawKey.indexOf('|');
        if (sep < 0) {
            return rawKey.trim().toLowerCase(Locale.ROOT);
        }
        return canonicalProviderForDuplicate(rawKey.substring(0, sep)).toLowerCase(Locale.ROOT)
                + "|" + normalizeRef(rawKey.substring(sep + 1));
    }

    private static String canonicalProviderForDuplicate(String rawProvider) {
        if (rawProvider == null) {
            return "";
        }
        String upper = rawProvider.trim().toUpperCase(Locale.ROOT);
        return switch (upper) {
            case "RAZORPAY_SETTLEMENT" -> "RAZORPAY";
            case "STRIPE_US" -> "STRIPE";
            case "CASHFREE_SETTLEMENT" -> "CASHFREE";
            case "HDFC_NODAL", "HDFC_BANK_STATEMENT", "HDFC_CMS" -> "HDFC";
            default -> upper;
        };
    }

    private void validateItemInput(SettlementBatchItemInput input, int rowNum) {
        if (input == null) {
            throw new IllegalArgumentException("Item at row " + rowNum + " must not be null");
        }
        if (input.externalReference() == null || input.externalReference().isBlank()) {
            throw new IllegalArgumentException("externalReference must not be blank at row " + rowNum);
        }
        if (input.settledAmountPaise() <= 0) {
            throw new IllegalArgumentException("settledAmountPaise must be positive at row " + rowNum);
        }
        if (input.reportedFeePaise() < 0) {
            throw new IllegalArgumentException("reportedFeePaise must not be negative at row " + rowNum);
        }
        if (input.settledAt() == null) {
            throw new IllegalArgumentException("settledAt must not be null at row " + rowNum);
        }
        if (input.rawNarration() == null || input.rawNarration().isBlank()) {
            throw new IllegalArgumentException("rawNarration must not be blank at row " + rowNum);
        }
        if (input.rawNarration().length() > MAX_NARRATION_LENGTH) {
            throw new IllegalArgumentException(
                    "rawNarration must not exceed " + MAX_NARRATION_LENGTH + " characters at row " + rowNum);
        }
    }

    private String computeJsonBatchSha256(List<SettlementBatchItemInput> items) {
        try {
            byte[] bytes = objectMapper.writeValueAsBytes(items);
            return sha256Hex(bytes);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to serialize JSON settlement batch for hashing", ex);
        }
    }

    private String sha256Hex(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", ex);
        }
    }

    private ReconciliationBatchSummary toBatchSummary(
            SettlementBatchEntity batch,
            List<SettlementItemEntity> items,
            List<ReconciliationBreakEntity> breaks) {
        Map<UUID, SettlementItemEntity> itemsById = items.stream()
                .collect(Collectors.toMap(SettlementItemEntity::getId, Function.identity()));

        List<SettlementItemView> itemViews = items.stream()
                .map(this::toItemView)
                .toList();
        List<ReconciliationBreakView> breakViews = breaks.stream()
                .map(b -> toBreakView(b, itemsById.get(b.getSettlementItemId()), batch.getSourceProvider()))
                .toList();

        return new ReconciliationBatchSummary(
                batch.getId(),
                batch.getBatchReference(),
                batch.getSourceProvider(),
                batch.getFileSha256().trim(),
                batch.getStatus(),
                batch.getTotalRows(),
                batch.getMatchedExactCount(),
                batch.getMatchedFeeAdjustedCount(),
                batch.getMatchedFuzzyCount(),
                batch.getBreakCount(),
                batch.getUploadedBy(),
                batch.getCreatedAt(),
                batch.getCompletedAt(),
                itemViews,
                breakViews);
    }

    private SettlementItemView toItemView(SettlementItemEntity item) {
        return new SettlementItemView(
                item.getId(),
                item.getRowNumber(),
                item.getExternalReference(),
                item.getSettledAmountPaise(),
                item.getReportedFeePaise(),
                item.getCurrency().trim(),
                item.getSettledAt(),
                item.getRawNarration(),
                item.getMatchStatus(),
                item.getMatchedJournalEntryId(),
                item.getMatchConfidence(),
                item.getMatchNotes());
    }

    private ReconciliationBreakView toBreakView(
            ReconciliationBreakEntity brk,
            SettlementItemEntity item,
            String sourceProvider) {
        return new ReconciliationBreakView(
                brk.getId(),
                brk.getBatchId(),
                brk.getSettlementItemId(),
                sourceProvider,
                item.getExternalReference(),
                item.getSettledAmountPaise(),
                item.getReportedFeePaise(),
                item.getCurrency().trim(),
                item.getSettledAt(),
                item.getRawNarration(),
                brk.getCandidateJournalEntryId(),
                brk.getBreakReason(),
                brk.getVariancePaise(),
                brk.getStatus(),
                brk.getCreatedAt(),
                brk.getResolvedAt());
    }
}
