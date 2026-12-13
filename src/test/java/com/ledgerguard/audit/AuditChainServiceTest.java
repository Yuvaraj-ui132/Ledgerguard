package com.ledgerguard.audit;

import tools.jackson.databind.ObjectMapper;
import com.ledgerguard.shared.AuditHelper;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AuditChainServiceTest {

    private static final String TEST_SECRET = "commit67-dedicated-audit-hmac-secret-at-least-32-bytes";

    private AuditChainEventRepository repository;
    private TrialBalanceProvider trialBalanceProvider;
    private JdbcTemplate jdbcTemplate;
    private ObjectMapper objectMapper;
    private AuditHelper auditHelper;
    private AuditChainService service;

    @BeforeEach
    void setUp() {
        repository = mock(AuditChainEventRepository.class);
        trialBalanceProvider = mock(TrialBalanceProvider.class);
        jdbcTemplate = mock(JdbcTemplate.class);
        objectMapper = new ObjectMapper();
        auditHelper = new AuditHelper();
        service = new AuditChainService(
                repository,
                trialBalanceProvider,
                jdbcTemplate,
                objectMapper,
                auditHelper,
                TEST_SECRET
        );
    }

    @Test
    void recordEventUsesKeyedHmacOverAllCanonicalFieldsAndDetectsAnyFieldTampering() {
        UUID aggregateId = UUID.randomUUID();
        when(repository.findTopByOrderBySequenceNumberDesc()).thenReturn(Optional.empty());
        when(repository.saveAndFlush(any())).thenAnswer(inv -> inv.getArgument(0));

        service.recordEvent(
                "RECONCILIATION_BATCH_UPLOADED",
                "RECONCILIATION_BATCH",
                aggregateId,
                Map.of("totalRows", 5)
        );

        ArgumentCaptor<AuditChainEventEntity> savedCaptor = ArgumentCaptor.forClass(AuditChainEventEntity.class);
        verify(repository).saveAndFlush(savedCaptor.capture());
        AuditChainEventEntity intact = savedCaptor.getValue();

        assertThat(intact.getRecordHash()).hasSize(64);

        // Intact verifies cleanly
        when(repository.findAll(any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(intact), PageRequest.of(0, 500), 1));
        assertThat(service.verifyIntegrity().valid()).isTrue();

        // Tampering ANY canonical metadata field (eventType, actorRole, aggregateId, aggregateType) must fail verification
        AuditChainEventEntity tamperedEventType = cloneEvent(
                intact, "PAYMENT_CAPTURED", intact.getAggregateType(), intact.getAggregateId(),
                intact.getActorId(), intact.getActorRole());
        when(repository.findAll(any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(tamperedEventType), PageRequest.of(0, 500), 1));
        assertThat(service.verifyIntegrity().valid()).isFalse();

        AuditChainEventEntity tamperedActorRole = cloneEvent(
                intact, intact.getEventType(), intact.getAggregateType(), intact.getAggregateId(),
                intact.getActorId(), "ROLE_ADMIN");
        when(repository.findAll(any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(tamperedActorRole), PageRequest.of(0, 500), 1));
        assertThat(service.verifyIntegrity().valid()).isFalse();

        AuditChainEventEntity tamperedAggregateId = cloneEvent(
                intact, intact.getEventType(), intact.getAggregateType(), UUID.randomUUID(),
                intact.getActorId(), intact.getActorRole());
        when(repository.findAll(any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(tamperedAggregateId), PageRequest.of(0, 500), 1));
        assertThat(service.verifyIntegrity().valid()).isFalse();

        // Verification with a different HMAC secret must also fail
        AuditChainService wrongKeyVerifier = new AuditChainService(
                repository, trialBalanceProvider, jdbcTemplate, objectMapper, auditHelper,
                "different-hmac-key-not-matching-original-32-bytes"
        );
        when(repository.findAll(any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(intact), PageRequest.of(0, 500), 1));
        assertThat(wrongKeyVerifier.verifyIntegrity().valid()).isFalse();
    }

    @Test
    void verifyIntegrityIteratesPagedBatchesOf500AndDetectsSequenceGaps() {
        Instant t1 = Instant.parse("2026-12-01T10:00:00Z").truncatedTo(ChronoUnit.MICROS);
        Instant t2 = Instant.parse("2026-12-01T10:01:00Z").truncatedTo(ChronoUnit.MICROS);
        UUID id1 = UUID.randomUUID();
        UUID id2 = UUID.randomUUID();
        String payloadHash = "a".repeat(64);

        String hash1 = service.computeRecordHash(
                1L, AuditChainService.GENESIS_HASH, "EVT_1", "AGG", id1, "ops.alice", "ROLE_OPS_MAKER", payloadHash, t1);
        AuditChainEventEntity e1 = new AuditChainEventEntity(
                1L, "EVT_1", "AGG", id1, "ops.alice", "ROLE_OPS_MAKER",
                payloadHash, AuditChainService.GENESIS_HASH, hash1, t1);

        String hash2 = service.computeRecordHash(
                2L, hash1, "EVT_2", "AGG", id2, "lead.bob", "ROLE_OPS_CHECKER", payloadHash, t2);
        AuditChainEventEntity e2 = new AuditChainEventEntity(
                2L, "EVT_2", "AGG", id2, "lead.bob", "ROLE_OPS_CHECKER",
                payloadHash, hash1, hash2, t2);

        Pageable p0 = PageRequest.of(0, 500, Sort.by(Sort.Direction.ASC, "sequenceNumber"));
        Pageable p1 = PageRequest.of(1, 500, Sort.by(Sort.Direction.ASC, "sequenceNumber"));
        when(repository.findAll(p0)).thenReturn(new PageImpl<>(List.of(e1), PageRequest.of(0, 1, p0.getSort()), 2));
        when(repository.findAll(p1)).thenReturn(new PageImpl<>(List.of(e2), PageRequest.of(1, 1, p1.getSort()), 2));

        AuditIntegrityReport report = service.verifyIntegrity();
        assertThat(report.valid()).isTrue();
        assertThat(report.verifiedCount()).isEqualTo(2L);
        assertThat(report.status()).isEqualTo(AuditChainService.STATUS_VALID);

        verify(repository, times(1)).findAll(p0);
        verify(repository, times(1)).findAll(p1);

        // Sequence gap (1 -> 3) must fail
        AuditChainEventEntity e3Gap = new AuditChainEventEntity(
                3L, "EVT_3", "AGG", id2, "lead.bob", "ROLE_OPS_CHECKER",
                payloadHash, hash1, hash2, t2);
        when(repository.findAll(p1)).thenReturn(new PageImpl<>(List.of(e3Gap), PageRequest.of(1, 1, p1.getSort()), 2));
        AuditIntegrityReport gapReport = service.verifyIntegrity();
        assertThat(gapReport.valid()).isFalse();
        assertThat(gapReport.firstCorruptedSequence()).isEqualTo(2L);
    }

    @Test
    void auditChainServiceFailsClosedOnWeakOrPlaceholderSecretInProdAndCloud() {
        MockEnvironment cloudEnv = new MockEnvironment().withProperty("spring.profiles.active", "cloud");
        cloudEnv.setActiveProfiles("cloud");

        assertThatThrownBy(() -> new AuditChainService(
                repository,
                trialBalanceProvider,
                jdbcTemplate,
                objectMapper,
                auditHelper,
                "ledgerguard-dev-hmac-sha256-secret-key-min-32-bytes",
                cloudEnv
        )).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Fail-closed security error");

        assertThatThrownBy(() -> new AuditChainService(
                repository,
                trialBalanceProvider,
                jdbcTemplate,
                objectMapper,
                auditHelper,
                "too-short",
                cloudEnv
        )).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void verifyIntegrityClearsEntityManagerPerPageAndSummaryReusesShortLivedCacheUntilInvalidated() {
        EntityManager entityManager = mock(EntityManager.class);
        ReflectionTestUtils.setField(service, "entityManager", entityManager);

        Instant t1 = Instant.parse("2026-12-01T10:00:00Z").truncatedTo(ChronoUnit.MICROS);
        Instant t2 = Instant.parse("2026-12-01T10:01:00Z").truncatedTo(ChronoUnit.MICROS);
        UUID id1 = UUID.randomUUID();
        UUID id2 = UUID.randomUUID();
        String payloadHash = "a".repeat(64);

        String hash1 = service.computeRecordHash(
                1L, AuditChainService.GENESIS_HASH, "EVT_1", "AGG", id1, "ops.alice", "ROLE_OPS_MAKER", payloadHash, t1);
        AuditChainEventEntity e1 = new AuditChainEventEntity(
                1L, "EVT_1", "AGG", id1, "ops.alice", "ROLE_OPS_MAKER",
                payloadHash, AuditChainService.GENESIS_HASH, hash1, t1);
        String hash2 = service.computeRecordHash(
                2L, hash1, "EVT_2", "AGG", id2, "lead.bob", "ROLE_OPS_CHECKER", payloadHash, t2);
        AuditChainEventEntity e2 = new AuditChainEventEntity(
                2L, "EVT_2", "AGG", id2, "lead.bob", "ROLE_OPS_CHECKER",
                payloadHash, hash1, hash2, t2);

        Pageable p0 = PageRequest.of(0, 500, Sort.by(Sort.Direction.ASC, "sequenceNumber"));
        Pageable p1 = PageRequest.of(1, 500, Sort.by(Sort.Direction.ASC, "sequenceNumber"));
        when(repository.findAll(p0)).thenReturn(new PageImpl<>(List.of(e1), PageRequest.of(0, 1, p0.getSort()), 2));
        when(repository.findAll(p1)).thenReturn(new PageImpl<>(List.of(e2), PageRequest.of(1, 1, p1.getSort()), 2));
        when(repository.count()).thenReturn(2L);
        when(trialBalanceProvider.snapshot()).thenReturn(new TrialBalanceSnapshot(2, 0L, 0L, 0L, 0L, 0L, 0L));

        AuditSummaryResponse first = service.getSummary();
        AuditSummaryResponse second = service.getSummary();
        assertThat(first.chainIntegrityValid()).isTrue();
        assertThat(second.chainIntegrityValid()).isTrue();

        // Two-page verifyIntegrity cleared persistence context once per page and second getSummary hit cache
        verify(entityManager, times(2)).clear();
        verify(repository, times(1)).findAll(p0);
        verify(repository, times(1)).findAll(p1);

        // recordEvent invalidates cache so subsequent getSummary rescans
        when(repository.findTopByOrderBySequenceNumberDesc()).thenReturn(Optional.of(e2));
        when(repository.saveAndFlush(any())).thenAnswer(inv -> inv.getArgument(0));
        service.recordEvent("EVT_3", "AGG", id1, Map.of("ok", true));
        service.getSummary();
        verify(repository, times(2)).findAll(p0);
    }

    private AuditChainEventEntity cloneEvent(
            AuditChainEventEntity src,
            String eventType,
            String aggregateType,
            UUID aggregateId,
            String actorId,
            String actorRole) {
        AuditChainEventEntity copy = new AuditChainEventEntity(
                src.getSequenceNumber(),
                eventType,
                aggregateType,
                aggregateId,
                actorId,
                actorRole,
                src.getPayloadSha256(),
                src.getPreviousHash(),
                src.getRecordHash(),
                src.getOccurredAt()
        );
        ReflectionTestUtils.setField(copy, "id", src.getId());
        return copy;
    }
}
