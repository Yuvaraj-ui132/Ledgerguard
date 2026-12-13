package com.ledgerguard;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.ledgerguard.ledger.AccountType;
import com.ledgerguard.ledger.AccountView;
import com.ledgerguard.ledger.LedgerFacade;
import com.ledgerguard.outbox.OutboxEventEnvelope;
import com.ledgerguard.outbox.OutboxRelayWorker;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.logging.LogLevel;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.KafkaException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.reset;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "logging.level.org.springframework.transaction=DEBUG",
        "logging.level.org.springframework.transaction.interceptor=TRACE",
        "logging.level.org.springframework.orm.jpa=DEBUG",
        "logging.level.org.hibernate.SQL=DEBUG",
        "logging.level.org.hibernate.orm.jdbc.bind=TRACE"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Testcontainers
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class KafkaOutboxEndToEndIT {

    private static final Logger log = LoggerFactory.getLogger(KafkaOutboxEndToEndIT.class);
    private static final String OUTBOX_TOPIC = "ledgerguard.domain.events";
    private static final String CONSUMER_GROUP = "ledgerguard-outbox-consumer";

    @BeforeAll
    static void enableTransactionAndSqlDebugLogging() {
        LoggingSystem loggingSystem = LoggingSystem.get(KafkaOutboxEndToEndIT.class.getClassLoader());
        loggingSystem.setLogLevel("org.springframework.transaction", LogLevel.DEBUG);
        loggingSystem.setLogLevel("org.springframework.transaction.interceptor", LogLevel.TRACE);
        loggingSystem.setLogLevel("org.springframework.orm.jpa", LogLevel.DEBUG);
        loggingSystem.setLogLevel("org.hibernate.SQL", LogLevel.DEBUG);
        loggingSystem.setLogLevel("org.hibernate.orm.jdbc.bind", LogLevel.TRACE);
    }

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres"))
            .withDatabaseName("ledgerguard")
            .withUsername("ledgerguard")
            .withPassword("ledgerguard");

    @Container
    static final KafkaContainer KAFKA = new KafkaContainer(DockerImageName.parse("apache/kafka-native:3.8.0"));

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        registry.add("ledgerguard.outbox.enabled", () -> "true");
        registry.add("ledgerguard.outbox.scheduling-enabled", () -> "false");
        registry.add("ledgerguard.outbox.kafka-enabled", () -> "true");
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private LedgerFacade ledgerFacade;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private OutboxRelayWorker outboxRelayWorker;

    @SuppressWarnings({"rawtypes", "unchecked"})
    @MockitoSpyBean
    private KafkaTemplate kafkaTemplate;

    @Test
    void relaysToKafkaDeduplicatesInboxAndSupportsAdminDeadLetterReplay() throws Exception {
        String ingestionBearer = TestJwtFactory.bearer("svc.ingestion", "INGESTION");
        String makerBearer = TestJwtFactory.bearer("ops.alice", "OPS_MAKER");
        String adminBearer = TestJwtFactory.bearer("sec.admin", "ADMIN");

        AccountView clearingAsset = ledgerFacade.createAccount(
                "KAFKA-CLR-" + UUID.randomUUID().toString().substring(0, 8),
                "Gateway Clearing Asset",
                AccountType.ASSET,
                "INR",
                false
        );
        AccountView merchantLiability = ledgerFacade.createAccount(
                "KAFKA-MERCH-" + UUID.randomUUID().toString().substring(0, 8),
                "Merchant Payable Liability",
                AccountType.LIABILITY,
                "INR",
                false
        );

        // 1. At-least-once relay + idempotent consumer deduplication
        UUID firstJournalId = capturePayment(
                ingestionBearer,
                "PAY-KAFKA-1-" + UUID.randomUUID(),
                merchantLiability.id(),
                clearingAsset.id(),
                75_000L,
                "Kafka E2E initial payment"
        );

        Map<String, Object> firstOutboxRow = jdbcTemplate.queryForMap(
                "SELECT id, aggregate_type, aggregate_id, event_type, created_at, payload::text AS payload, status FROM outbox_events WHERE aggregate_id = ?",
                firstJournalId
        );
        UUID firstEventId = (UUID) firstOutboxRow.get("id");
        assertThat(firstOutboxRow.get("status")).isEqualTo("PENDING");

        outboxRelayWorker.relayPendingEvents();

        Map<String, Object> firstPostRelayRow = jdbcTemplate.queryForMap(
                "SELECT status, retry_count, next_attempt_at, last_error FROM outbox_events WHERE id = ?",
                firstEventId
        );
        log.info("Post-first-relay outbox row for {} on thread [{}]: status={}, retry_count={}, next_attempt_at={}, last_error={}",
                firstEventId,
                Thread.currentThread().getName(),
                firstPostRelayRow.get("status"),
                firstPostRelayRow.get("retry_count"),
                firstPostRelayRow.get("next_attempt_at"),
                firstPostRelayRow.get("last_error"));

        String firstStatusAfterRelay = jdbcTemplate.queryForObject(
                "SELECT status FROM outbox_events WHERE id = ?",
                String.class,
                firstEventId
        );
        assertThat(firstStatusAfterRelay).isEqualTo("PUBLISHED");

        awaitCondition(Duration.ofSeconds(20), () -> countProcessedInboxEvents(firstEventId) == 1);

        // Re-publish exact duplicate OutboxEventEnvelope to Kafka and prove inbox stays at count 1
        long offsetBeforeDuplicate = totalCommittedOffset();
        Instant occurredAt = ((Timestamp) firstOutboxRow.get("created_at")).toInstant();
        OutboxEventEnvelope duplicateEnvelope = new OutboxEventEnvelope(
                firstEventId,
                (String) firstOutboxRow.get("aggregate_type"),
                (UUID) firstOutboxRow.get("aggregate_id"),
                (String) firstOutboxRow.get("event_type"),
                occurredAt,
                (String) firstOutboxRow.get("payload")
        );
        String duplicateJson = objectMapper.writeValueAsString(duplicateEnvelope);
        kafkaTemplate.send(OUTBOX_TOPIC, firstJournalId.toString(), duplicateJson).get(5, TimeUnit.SECONDS);

        awaitCondition(Duration.ofSeconds(15), () -> totalCommittedOffset() >= offsetBeforeDuplicate + 1);
        assertThat(countProcessedInboxEvents(firstEventId)).isEqualTo(1);

        // 1b. Poison Kafka messages (malformed JSON & incomplete envelope) must not stall the consumer partition
        long offsetBeforePoison = totalCommittedOffset();
        kafkaTemplate.send(OUTBOX_TOPIC, "poison-1", "{corrupt-poison-json").get(5, TimeUnit.SECONDS);
        kafkaTemplate.send(OUTBOX_TOPIC, "poison-2", "{\"foo\":\"bar\"}").get(5, TimeUnit.SECONDS);
        awaitCondition(Duration.ofSeconds(15), () -> totalCommittedOffset() >= offsetBeforePoison + 2);

        // 1c. Poison outbox row (null payload) in same batch must NOT starve a healthy outbox row
        UUID corruptEventId = UUID.randomUUID();
        jdbcTemplate.update(
                """
                INSERT INTO outbox_events (id, aggregate_type, aggregate_id, event_type, payload, status, retry_count, next_attempt_at, created_at)
                VALUES (?, 'JOURNAL_ENTRY', ?, 'CorruptEvent', 'null'::jsonb, 'PENDING', 0, NOW() - INTERVAL '1 second', NOW())
                """,
                corruptEventId,
                UUID.randomUUID()
        );
        UUID healthyBatchJournalId = capturePayment(
                ingestionBearer,
                "PAY-KAFKA-BATCH-" + UUID.randomUUID(),
                merchantLiability.id(),
                clearingAsset.id(),
                15_000L,
                "Healthy event alongside poison outbox row"
        );
        UUID healthyBatchEventId = jdbcTemplate.queryForObject(
                "SELECT id FROM outbox_events WHERE aggregate_id = ?",
                UUID.class,
                healthyBatchJournalId
        );
        outboxRelayWorker.relayPendingEvents();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM outbox_events WHERE id = ?",
                String.class,
                healthyBatchEventId
        )).isEqualTo("PUBLISHED");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT retry_count FROM outbox_events WHERE id = ?",
                Integer.class,
                corruptEventId
        )).isEqualTo(1);
        jdbcTemplate.update(
                "UPDATE outbox_events SET next_attempt_at = NOW() + INTERVAL '1 hour' WHERE id = ?",
                corruptEventId
        );
        awaitCondition(Duration.ofSeconds(20), () -> countProcessedInboxEvents(healthyBatchEventId) == 1);

        // 2. Dead-letter transition on 5 failed Kafka sends + Admin replay
        UUID failingJournalId = capturePayment(
                ingestionBearer,
                "PAY-KAFKA-2-" + UUID.randomUUID(),
                merchantLiability.id(),
                clearingAsset.id(),
                25_000L,
                "Kafka E2E dead-letter replay payment"
        );
        UUID failingEventId = jdbcTemplate.queryForObject(
                "SELECT id FROM outbox_events WHERE aggregate_id = ?",
                UUID.class,
                failingJournalId
        );

        doReturn(CompletableFuture.failedFuture(new KafkaException("Simulated Kafka broker outage")))
                .when(kafkaTemplate)
                .send(anyString(), eq(failingJournalId.toString()), anyString());

        for (int attempt = 1; attempt <= 5; attempt++) {
            outboxRelayWorker.relayPendingEvents();
            if (attempt < 5) {
                jdbcTemplate.update(
                        "UPDATE outbox_events SET next_attempt_at = NOW() - INTERVAL '1 second' WHERE id = ?",
                        failingEventId
                );
            }
        }

        Map<String, Object> dlqRow = jdbcTemplate.queryForMap(
                "SELECT status, retry_count, last_error FROM outbox_events WHERE id = ?",
                failingEventId
        );
        assertThat(dlqRow.get("status")).isEqualTo("DEAD_LETTER");
        assertThat(((Number) dlqRow.get("retry_count")).intValue()).isEqualTo(5);
        assertThat((String) dlqRow.get("last_error")).contains("Simulated Kafka broker outage");

        // Non-ADMIN roles receive 403 Forbidden on /api/v1/outbox/**
        mockMvc.perform(get("/api/v1/outbox/dead-letters")
                        .header("Authorization", makerBearer))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/v1/outbox/dead-letters/{eventId}/replay", failingEventId)
                        .header("Authorization", ingestionBearer))
                .andExpect(status().isForbidden());

        // ADMIN inspects DLQ list
        mockMvc.perform(get("/api/v1/outbox/dead-letters")
                        .header("Authorization", adminBearer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value(failingEventId.toString()))
                .andExpect(jsonPath("$[0].status").value("DEAD_LETTER"))
                .andExpect(jsonPath("$[0].retryCount").value(5));

        // Restore broker and replay via ADMIN API
        reset(kafkaTemplate);

        mockMvc.perform(post("/api/v1/outbox/dead-letters/{eventId}/replay", failingEventId)
                        .header("Authorization", adminBearer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(failingEventId.toString()))
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.retryCount").value(0))
                .andExpect(jsonPath("$.lastError").doesNotExist());

        // Replaying an already PUBLISHED event, an already PENDING event, or a missing event returns 409 / 404
        mockMvc.perform(post("/api/v1/outbox/dead-letters/{eventId}/replay", firstEventId)
                        .header("Authorization", adminBearer))
                .andExpect(status().isConflict());
        mockMvc.perform(post("/api/v1/outbox/dead-letters/{eventId}/replay", failingEventId)
                        .header("Authorization", adminBearer))
                .andExpect(status().isConflict());
        mockMvc.perform(post("/api/v1/outbox/dead-letters/{eventId}/replay", UUID.randomUUID())
                        .header("Authorization", adminBearer))
                .andExpect(status().isNotFound());

        Map<String, Object> replayAuditRow = jdbcTemplate.queryForMap(
                "SELECT actor_id, actor_role FROM audit_chain_events WHERE aggregate_id = ? AND event_type = 'OUTBOX_DEAD_LETTER_REPLAYED'",
                failingEventId
        );
        assertThat(replayAuditRow.get("actor_id")).isEqualTo("sec.admin");
        assertThat(replayAuditRow.get("actor_role")).isEqualTo("ROLE_ADMIN");

        // Next relay cycle publishes to Kafka and inbox consumer records it once
        outboxRelayWorker.relayPendingEvents();

        Map<String, Object> postRelayRow = jdbcTemplate.queryForMap(
                "SELECT status, retry_count, next_attempt_at, last_error FROM outbox_events WHERE id = ?",
                failingEventId
        );
        log.info("Post-relay outbox row for {} on thread [{}]: status={}, retry_count={}, next_attempt_at={}, last_error={}",
                failingEventId,
                Thread.currentThread().getName(),
                postRelayRow.get("status"),
                postRelayRow.get("retry_count"),
                postRelayRow.get("next_attempt_at"),
                postRelayRow.get("last_error"));

        String finalStatus = jdbcTemplate.queryForObject(
                "SELECT status FROM outbox_events WHERE id = ?",
                String.class,
                failingEventId
        );
        assertThat(finalStatus).isEqualTo("PUBLISHED");

        awaitCondition(Duration.ofSeconds(20), () -> countProcessedInboxEvents(failingEventId) == 1);
    }

    private UUID capturePayment(
            String ingestionBearer,
            String referenceId,
            UUID sourceAccountId,
            UUID clearingAccountId,
            long amountPaise,
            String description) throws Exception {
        String body = """
                {
                  "referenceId": "%s",
                  "sourceAccountId": "%s",
                  "clearingAccountId": "%s",
                  "amountPaise": %d,
                  "description": "%s"
                }
                """.formatted(referenceId, sourceAccountId, clearingAccountId, amountPaise, description);

        MvcResult result = mockMvc.perform(post("/api/v1/payments")
                        .header("Authorization", ingestionBearer)
                        .header("Idempotency-Key", "idem-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andReturn();

        JsonNode json = objectMapper.readTree(result.getResponse().getContentAsString());
        return UUID.fromString(json.get("journalEntryId").asText());
    }

    private int countProcessedInboxEvents(UUID eventId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM processed_inbox_events WHERE event_id = ?",
                Integer.class,
                eventId
        );
        return count != null ? count : 0;
    }

    private long totalCommittedOffset() {
        try (AdminClient admin = AdminClient.create(Map.of(
                AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers()))) {
            Map<TopicPartition, OffsetAndMetadata> offsets = admin
                    .listConsumerGroupOffsets(CONSUMER_GROUP)
                    .partitionsToOffsetAndMetadata()
                    .get(5, TimeUnit.SECONDS);
            return offsets.values().stream()
                    .filter(o -> o != null)
                    .mapToLong(OffsetAndMetadata::offset)
                    .sum();
        } catch (Exception ex) {
            return 0L;
        }
    }

    private static void awaitCondition(Duration timeout, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(100);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }
}
