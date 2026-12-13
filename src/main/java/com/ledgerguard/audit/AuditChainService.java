package com.ledgerguard.audit;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import com.ledgerguard.shared.AuditHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

@Service
class AuditChainService implements AuditRecorder, AuditFacade {

    static final String GENESIS_HASH = "0".repeat(64);
    static final String STATUS_VALID = "CHAIN_VALID";
    static final String STATUS_COMPROMISED = "CHAIN_COMPROMISED";
    static final int VERIFICATION_BATCH_SIZE = 500;
    private static final String HMAC_ALG = "HmacSHA256";
    private static final String DEFAULT_DEV_AUDIT_SECRET =
            "ledgerguard-dev-hmac-sha256-secret-key-min-32-bytes";
    private static final Set<String> KNOWN_PLACEHOLDER_SECRETS = Set.of(
            DEFAULT_DEV_AUDIT_SECRET,
            "ledgerguard-local-jwt-hmac-sha256-secret-key-min-32-bytes",
            "ledgerguard-local-audit-hmac-sha256-secret-key-min-32-bytes",
            "ledgerguard-dev-audit-hmac-sha256-secret-key-min-32-bytes",
            "ledgerguard-test-hmac-sha256-secret-key-at-least-32-bytes",
            "ledgerguard-test-audit-hmac-sha256-secret-key-at-least-32-bytes",
            "replace-with-at-least-32-char-base64-or-hex-secret",
            "replace-with-distinct-at-least-32-char-audit-hmac-secret",
            "changeme",
            "secret",
            "dev-secret",
            "default-secret"
    );

    private final AuditChainEventRepository repository;
    private final TrialBalanceProvider trialBalanceProvider;
    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final AuditHelper auditHelper;
    private final byte[] hmacKeyBytes;
    @PersistenceContext
    private EntityManager entityManager;
    private volatile CachedIntegritySnapshot cachedIntegrity;

    private static final long SUMMARY_CACHE_TTL_SECONDS = 5L;

    private record CachedIntegritySnapshot(AuditIntegrityReport report, long totalCount, Instant cachedAt) {
    }

    AuditChainService(
            AuditChainEventRepository repository,
            TrialBalanceProvider trialBalanceProvider,
            JdbcTemplate jdbcTemplate,
            ObjectMapper objectMapper,
            AuditHelper auditHelper) {
        this(repository, trialBalanceProvider, jdbcTemplate, objectMapper, auditHelper,
                DEFAULT_DEV_AUDIT_SECRET, null);
    }

    AuditChainService(
            AuditChainEventRepository repository,
            TrialBalanceProvider trialBalanceProvider,
            JdbcTemplate jdbcTemplate,
            ObjectMapper objectMapper,
            AuditHelper auditHelper,
            String auditHmacSecret) {
        this(repository, trialBalanceProvider, jdbcTemplate, objectMapper, auditHelper, auditHmacSecret, "", null);
    }

    AuditChainService(
            AuditChainEventRepository repository,
            TrialBalanceProvider trialBalanceProvider,
            JdbcTemplate jdbcTemplate,
            ObjectMapper objectMapper,
            AuditHelper auditHelper,
            String auditHmacSecret,
            Environment environment) {
        this(repository, trialBalanceProvider, jdbcTemplate, objectMapper, auditHelper,
                auditHmacSecret, "", environment);
    }

    @Autowired
    AuditChainService(
            AuditChainEventRepository repository,
            TrialBalanceProvider trialBalanceProvider,
            JdbcTemplate jdbcTemplate,
            ObjectMapper objectMapper,
            AuditHelper auditHelper,
            @Value("${ledgerguard.security.audit-hmac-secret:}") String auditHmacSecret,
            @Value("${ledgerguard.security.jwt-secret:}") String jwtSecret,
            @Autowired(required = false) Environment environment) {
        validateHmacSecret(auditHmacSecret, jwtSecret, environment);
        this.repository = repository;
        this.trialBalanceProvider = trialBalanceProvider;
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
        this.auditHelper = auditHelper;
        this.hmacKeyBytes = auditHmacSecret.getBytes(StandardCharsets.UTF_8);
    }

    private static void validateHmacSecret(String auditHmacSecret, String jwtSecret, Environment environment) {
        boolean strictProfile = environment != null
                && !environment.acceptsProfiles(Profiles.of("local | dev | test"));
        String trimmedAudit = auditHmacSecret == null ? "" : auditHmacSecret.trim();
        String trimmedJwt = jwtSecret == null ? "" : jwtSecret.trim();
        if (strictProfile) {
            if (trimmedAudit.isEmpty() || trimmedAudit.getBytes(StandardCharsets.UTF_8).length < 32) {
                throw new IllegalStateException(
                        "Fail-closed security error: ledgerguard.security.audit-hmac-secret must be at least 32 bytes when local/dev/test profile is not active");
            }
            if (KNOWN_PLACEHOLDER_SECRETS.contains(trimmedAudit.toLowerCase(Locale.ROOT))) {
                throw new IllegalStateException(
                        "Fail-closed security error: ledgerguard.security.audit-hmac-secret must not use a dev/placeholder secret when local/dev/test profile is not active");
            }
            if (!trimmedJwt.isEmpty() && trimmedAudit.equals(trimmedJwt)) {
                throw new IllegalStateException(
                        "Fail-closed security error: ledgerguard.security.audit-hmac-secret must be distinct from ledgerguard.security.jwt-secret");
            }
        }
        if (auditHmacSecret == null || auditHmacSecret.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new IllegalArgumentException("ledgerguard.security.audit-hmac-secret must be at least 32 bytes for HmacSHA256");
        }
    }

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

        String normalizedEventType = eventType.trim();
        String normalizedAggregateType = aggregateType.trim();
        String payloadSha256 = sha256Hex(canonicalize(objectMapper.valueToTree(payload)));
        String actorId = auditHelper.currentActor().trim();
        String actorRole = auditHelper.currentActorRole().trim();
        Instant occurredAt = auditHelper.now().truncatedTo(ChronoUnit.MICROS);

        String recordHash = computeRecordHash(
                nextSeq,
                previousHash,
                normalizedEventType,
                normalizedAggregateType,
                aggregateId,
                actorId,
                actorRole,
                payloadSha256,
                occurredAt
        );

        repository.saveAndFlush(new AuditChainEventEntity(
                nextSeq,
                normalizedEventType,
                normalizedAggregateType,
                aggregateId,
                actorId,
                actorRole,
                payloadSha256,
                previousHash,
                recordHash,
                occurredAt
        ));
        this.cachedIntegrity = null;
    }

    @Override
    @Transactional(readOnly = true)
    public Page<AuditChainEventView> listEvents(Pageable pageable) {
        return repository.findAll(pageable).map(this::toView);
    }

    @Override
    @Transactional(readOnly = true)
    public AuditIntegrityReport verifyIntegrity() {
        String expectedPreviousHash = GENESIS_HASH;
        long expectedSequenceNumber = 1L;
        long verifiedCount = 0L;
        int page = 0;

        Page<AuditChainEventEntity> slice;
        do {
            Pageable pageable = PageRequest.of(
                    page,
                    VERIFICATION_BATCH_SIZE,
                    Sort.by(Sort.Direction.ASC, "sequenceNumber")
            );
            slice = repository.findAll(pageable);
            for (AuditChainEventEntity event : slice.getContent()) {
                if (event.getSequenceNumber() != expectedSequenceNumber) {
                    this.cachedIntegrity = null;
                    return new AuditIntegrityReport(
                            false,
                            verifiedCount,
                            Math.min(event.getSequenceNumber(), expectedSequenceNumber),
                            STATUS_COMPROMISED
                    );
                }

                String storedPrevHash = event.getPreviousHash().trim();
                String storedPayloadHash = event.getPayloadSha256().trim();
                String storedRecordHash = event.getRecordHash().trim();

                if (!MessageDigest.isEqual(
                        expectedPreviousHash.getBytes(StandardCharsets.UTF_8),
                        storedPrevHash.getBytes(StandardCharsets.UTF_8))) {
                    this.cachedIntegrity = null;
                    return new AuditIntegrityReport(false, verifiedCount, event.getSequenceNumber(), STATUS_COMPROMISED);
                }

                String recomputed = computeRecordHash(
                        event.getSequenceNumber(),
                        storedPrevHash,
                        event.getEventType().trim(),
                        event.getAggregateType().trim(),
                        event.getAggregateId(),
                        event.getActorId().trim(),
                        event.getActorRole().trim(),
                        storedPayloadHash,
                        event.getOccurredAt().truncatedTo(ChronoUnit.MICROS)
                );
                if (!MessageDigest.isEqual(
                        recomputed.getBytes(StandardCharsets.UTF_8),
                        storedRecordHash.getBytes(StandardCharsets.UTF_8))) {
                    this.cachedIntegrity = null;
                    return new AuditIntegrityReport(false, verifiedCount, event.getSequenceNumber(), STATUS_COMPROMISED);
                }

                expectedPreviousHash = storedRecordHash;
                expectedSequenceNumber++;
                verifiedCount++;
            }
            if (entityManager != null) {
                entityManager.clear();
            }
            page++;
        } while (slice.hasNext());

        AuditIntegrityReport validReport = new AuditIntegrityReport(true, verifiedCount, null, STATUS_VALID);
        this.cachedIntegrity = new CachedIntegritySnapshot(validReport, verifiedCount, auditHelper.now());
        return validReport;
    }

    @Override
    @Transactional(readOnly = true)
    public AuditSummaryResponse getSummary() {
        TrialBalanceSnapshot tb = trialBalanceProvider.snapshot();
        long eventCount = repository.count();
        AuditIntegrityReport integrity = resolveIntegrityForSummary(eventCount);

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
                eventCount,
                integrity.valid()
        );
    }

    private AuditIntegrityReport resolveIntegrityForSummary(long currentCount) {
        CachedIntegritySnapshot snapshot = this.cachedIntegrity;
        Instant now = auditHelper.now();
        if (snapshot != null
                && snapshot.report().valid()
                && snapshot.totalCount() == currentCount
                && !now.isAfter(snapshot.cachedAt().plusSeconds(SUMMARY_CACHE_TTL_SECONDS))) {
            return snapshot.report();
        }
        return verifyIntegrity();
    }

    String computeRecordHash(
            long sequenceNumber,
            String previousHash,
            String eventType,
            String aggregateType,
            UUID aggregateId,
            String actorId,
            String actorRole,
            String payloadSha256,
            Instant occurredAt) {
        String preimage = sequenceNumber
                + "|" + previousHash
                + "|" + encodeField(eventType)
                + "|" + encodeField(aggregateType)
                + "|" + aggregateId
                + "|" + encodeField(actorId)
                + "|" + encodeField(actorRole)
                + "|" + payloadSha256
                + "|" + DateTimeFormatter.ISO_INSTANT.format(occurredAt);
        return hmacSha256Hex(preimage.getBytes(StandardCharsets.UTF_8));
    }

    private String encodeField(String value) {
        String safe = value == null ? "" : value;
        return safe.length() + ":" + safe;
    }

    private String hmacSha256Hex(byte[] data) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALG);
            mac.init(new SecretKeySpec(hmacKeyBytes, HMAC_ALG));
            return HexFormat.of().formatHex(mac.doFinal(data));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HMAC-SHA256 calculation failed", ex);
        }
    }

    private JsonNode canonicalize(JsonNode node) {
        if (node.isObject()) {
            TreeMap<String, JsonNode> sorted = new TreeMap<>();
            node.properties().forEach(entry -> sorted.put(entry.getKey(), canonicalize(entry.getValue())));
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
        } catch (JacksonException ex) {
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
