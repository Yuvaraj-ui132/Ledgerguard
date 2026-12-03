package com.ledgerguard.triage;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

@Service
@RequiredArgsConstructor
class BreakMemoryService implements BreakMemoryRecorder {

    private final ResolvedBreakMemoryRepository memoryRepository;
    private final BreakEmbeddingService embeddingService;
    private final PiiRedactor piiRedactor;

    @Override
    @Transactional
    public void recordApprovedBreakResolution(
            UUID breakId,
            String provider,
            String breakReason,
            String rawNarration,
            ProposedAction approvedAction,
            UUID debitAccountId,
            UUID creditAccountId,
            String rationale) {
        if (breakId == null) {
            throw new IllegalArgumentException("breakId must not be null");
        }
        if (approvedAction == null) {
            throw new IllegalArgumentException("approvedAction must not be null");
        }

        String safeProvider = (provider == null || provider.isBlank()) ? "UNKNOWN" : provider.trim();
        String safeReason = (breakReason == null || breakReason.isBlank()) ? "UNKNOWN" : breakReason.trim();
        String normalizedPattern = embeddingService.normalizePattern(safeProvider, safeReason, rawNarration);
        float[] embedding = embeddingService.embed(safeProvider, safeReason, rawNarration);
        String sanitizedRationale = (rationale == null || rationale.isBlank())
                ? "Approved break resolution"
                : piiRedactor.redact(rationale.trim());

        memoryRepository.upsertMemory(
                UUID.randomUUID(),
                breakId,
                safeProvider,
                safeReason,
                normalizedPattern,
                approvedAction.name(),
                debitAccountId,
                creditAccountId,
                sanitizedRationale,
                embedding
        );
    }

    @Transactional(readOnly = true)
    List<ResolvedBreakPrecedent> findSimilarPrecedents(
            String provider,
            String breakReason,
            String rawNarration,
            int limit,
            double minSimilarity) {
        String safeProvider = (provider == null || provider.isBlank()) ? "UNKNOWN" : provider.trim();
        String safeReason = (breakReason == null || breakReason.isBlank()) ? "UNKNOWN" : breakReason.trim();
        float[] queryVector = embeddingService.embed(safeProvider, safeReason, rawNarration);
        return memoryRepository.findTopSimilar(queryVector, limit).stream()
                .filter(p -> p.similarity() >= minSimilarity)
                .toList();
    }
}
