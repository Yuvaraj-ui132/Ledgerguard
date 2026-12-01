package com.ledgerguard.audit;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ledgerguard.shared.AuditHelper;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.List;
import java.util.TreeMap;
import java.util.UUID;

@Service
@RequiredArgsConstructor
class AuditChainService implements AuditRecorder, AuditFacade {

    static final String GENESIS_HASH = "0".repeat(64);
    static final String STATUS_VALID = "CHAIN_VALID";
    static final String STATUS_COMPROMISED = "CHAIN_COMPROMISED";

    private final AuditChainEventRepository repository;
    private final TrialBalanceProvider trialBalanceProvider;
    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final AuditHelper auditHelper;

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void recordEvent(String eventType, String aggregateType, UUID aggregateId, Object payload) {
        if (eventType == null || eventType.isBlank()) {
            throw new IllegalArgumentException("eventType must not be blank");
        }
        if (aggregateType == null || aggregateType.isBlank()) {
            throw new IllegalArgumentException("aggregateType must not be blank");
        }
        if (aggregateId == null) {
            throw new IllegalArgumentException("aggregateId must not be null");
        }
        if (payload == null) {
            throw new IllegalArgumentException("payload must not be null");
        }

        // Serialize chain head appends across concurrent transactions using a transaction-scoped advisory lock.
        jdbcTemplate.execute("SELECT pg_advisory_xact_lock(hashtext('ledgerguard_audit_chain'))");

        var latest = repository.findTopByOrderBySequenceNumberDesc();
        long nextSeq = latest.map(e -> e.getSequenceNumber() + 1L).orElse(1L);
        String previousHash = latest.map(e -> e.getRecordHash().trim()).orElse(GENESIS_HASH);

        String payloadSha256 = sha256Hex(canonicalize(objectMapper.valueToTree(payload)));
        String actorId = auditHelper.currentActor();
        String actorRole = auditHelper.currentActorRole();
        Instant occurredAt = auditHelper.now().truncatedTo(ChronoUnit.MICROS);

        String recordHash = computeRecordHash(nextSeq, previousHash, payloadSha256, actorId, occurredAt);

        repository.saveAndFlush(new AuditChainEventEntity(
                nextSeq,
                eventType.trim(),
                aggregateType.trim(),
                aggregateId,
                actorId,
                actorRole,
                payloadSha256,
                previousHash,
                recordHash,
                occurredAt
        ));
    }

    @Override
    @Transactional(readOnly = true)
    public Page<AuditChainEventView> listEvents(Pageable pageable) {
        return repository.findAll(pageable).map(this::toView);
    }

    @Override
    @Transactional(readOnly = true)
    public AuditIntegrityReport verifyIntegrity() {
        List<AuditChainEventEntity> events = repository.findAllByOrderBySequenceNumberAsc();
        String expectedPreviousHash = GENESIS_HASH;
        long verifiedCount = 0L;

        for (AuditChainEventEntity event : events) {
            String storedPrevHash = event.getPreviousHash().trim();
            String storedPayloadHash = event.getPayloadSha256().trim();
            String storedRecordHash = event.getRecordHash().trim();

            if (!expectedPreviousHash.equals(storedPrevHash)) {
                return new AuditIntegrityReport(false, verifiedCount, event.getSequenceNumber(), STATUS_COMPROMISED);
            }

            String recomputed = computeRecordHash(
                    event.getSequenceNumber(),
                    storedPrevHash,
                    storedPayloadHash,
                    event.getActorId(),
                    event.getOccurredAt().truncatedTo(ChronoUnit.MICROS)
            );
            if (!recomputed.equals(storedRecordHash)) {
                return new AuditIntegrityReport(false, verifiedCount, event.getSequenceNumber(), STATUS_COMPROMISED);
            }

            expectedPreviousHash = storedRecordHash;
            verifiedCount++;
        }

        return new AuditIntegrityReport(true, verifiedCount, null, STATUS_VALID);
    }

    @Override
    @Transactional(readOnly = true)
    public AuditSummaryResponse getSummary() {
        TrialBalanceSnapshot tb = trialBalanceProvider.snapshot();
        AuditIntegrityReport integrity = verifyIntegrity();

        long leftSide = Math.addExact(tb.totalAssetBalancePaise(), tb.totalExpenseBalancePaise());
        long rightSide = Math.addExact(
                Math.addExact(tb.totalLiabilityBalancePaise(), tb.totalEquityBalancePaise()),
                Math.addExact(tb.totalRevenueBalancePaise(), tb.totalClearingBalancePaise())
        );

        return new AuditSummaryResponse(
                tb.totalAccounts(),
                tb.totalAssetBalancePaise(),
                tb.totalLiabilityBalancePaise(),
                tb.totalRevenueBalancePaise(),
                tb.totalExpenseBalancePaise(),
                tb.totalEquityBalancePaise(),
                tb.totalClearingBalancePaise(),
                leftSide == rightSide,
                repository.count(),
                integrity.valid()
        );
    }

    private String computeRecordHash(
            long sequenceNumber,
            String previousHash,
            String payloadSha256,
            String actorId,
            Instant occurredAt) {
        String preimage = sequenceNumber
                + "|" + previousHash
                + "|" + payloadSha256
                + "|" + actorId
                + "|" + DateTimeFormatter.ISO_INSTANT.format(occurredAt);
        return sha256Bytes(preimage.getBytes(StandardCharsets.UTF_8));
    }

    private JsonNode canonicalize(JsonNode node) {
        if (node.isObject()) {
            TreeMap<String, JsonNode> sorted = new TreeMap<>();
            node.fields().forEachRemaining(entry -> sorted.put(entry.getKey(), canonicalize(entry.getValue())));
            ObjectNode result = objectMapper.createObjectNode();
            sorted.forEach(result::set);
            return result;
        }
        if (node.isArray()) {
            ArrayNode array = objectMapper.createArrayNode();
            for (JsonNode element : node) {
                array.add(canonicalize(element));
            }
            return array;
        }
        return node;
    }

    private String sha256Hex(JsonNode canonicalNode) {
        try {
            return sha256Bytes(objectMapper.writeValueAsBytes(canonicalNode));
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to canonicalize audit payload", ex);
        }
    }

    private String sha256Bytes(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", ex);
        }
    }

    private AuditChainEventView toView(AuditChainEventEntity entity) {
        return new AuditChainEventView(
                entity.getSequenceNumber(),
                entity.getId(),
                entity.getEventType(),
                entity.getAggregateType(),
                entity.getAggregateId(),
                entity.getActorId(),
                entity.getActorRole(),
                entity.getPayloadSha256().trim(),
                entity.getPreviousHash().trim(),
                entity.getRecordHash().trim(),
                entity.getOccurredAt()
        );
    }
}
