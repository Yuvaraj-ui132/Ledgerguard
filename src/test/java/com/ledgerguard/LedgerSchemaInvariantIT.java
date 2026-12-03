package com.ledgerguard;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@ActiveProfiles("test")
@Testcontainers
class LedgerSchemaInvariantIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres"))
            .withDatabaseName("ledgerguard")
            .withUsername("ledgerguard")
            .withPassword("ledgerguard");

    @DynamicPropertySource
    static void registerDataSourceProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private TransactionTemplate transactionTemplate;
    private UUID assetAccountId;
    private UUID clearingAccountId;

    @BeforeEach
    void setUp() {
        transactionTemplate = new TransactionTemplate(transactionManager);
        assetAccountId = ensureAccount("ASSET-CASH-" + UUID.randomUUID(), "Settlement Cash", "ASSET");
        clearingAccountId = ensureAccount("CLEARING-PG-" + UUID.randomUUID(), "Gateway Clearing", "CLEARING");
    }

    @Test
    void flywayAppliesV1MigrationCleanly() {
        Boolean v1Applied = jdbcTemplate.queryForObject(
                "SELECT success FROM flyway_schema_history WHERE version = '1'",
                Boolean.class
        );
        assertThat(v1Applied).isTrue();

        List<String> tables = jdbcTemplate.queryForList(
                """
                SELECT table_name
                FROM information_schema.tables
                WHERE table_schema = 'public'
                ORDER BY table_name
                """,
                String.class
        );
        assertThat(tables).contains(
                "accounts",
                "idempotency_keys",
                "journal_entries",
                "journal_postings",
                "outbox_events"
        );
    }

    @Test
    void rejectsUnbalancedJournalEntryAtCommit() {
        UUID entryId = UUID.randomUUID();
        String refId = "UNBALANCED-" + entryId;

        assertThatThrownBy(() -> transactionTemplate.executeWithoutResult(status -> {
            insertJournalEntry(entryId, refId, "Unbalanced payment test");
            insertPosting(entryId, assetAccountId, "DEBIT", 10_000L);   // ₹100.00
            insertPosting(entryId, clearingAccountId, "CREDIT", 9_900L); // ₹99.00
        }))
                .hasStackTraceContaining("Ledger zero-sum invariant violation");

        Integer persistedCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM journal_entries WHERE id = ?",
                Integer.class,
                entryId
        );
        assertThat(persistedCount).isZero();
    }

    @Test
    void rejectsJournalEntryWithFewerThanTwoPostingsAtCommit() {
        UUID entryId = UUID.randomUUID();
        String refId = "SINGLE-LEG-" + entryId;

        assertThatThrownBy(() -> transactionTemplate.executeWithoutResult(status -> {
            insertJournalEntry(entryId, refId, "Single-leg posting test");
            insertPosting(entryId, assetAccountId, "DEBIT", 10_000L);
        }))
                .hasStackTraceContaining("requires at least 2 postings");

        Integer persistedCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM journal_entries WHERE id = ?",
                Integer.class,
                entryId
        );
        assertThat(persistedCount).isZero();
    }

    @Test
    void commitsBalancedDoubleEntryJournalEntry() {
        UUID entryId = UUID.randomUUID();
        String refId = "BALANCED-" + entryId;

        transactionTemplate.executeWithoutResult(status -> {
            insertJournalEntry(entryId, refId, "Balanced ₹100.00 payment");
            insertPosting(entryId, assetAccountId, "DEBIT", 10_000L);
            insertPosting(entryId, clearingAccountId, "CREDIT", 10_000L);
        });

        Integer postingCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM journal_postings WHERE journal_entry_id = ?",
                Integer.class,
                entryId
        );
        assertThat(postingCount).isEqualTo(2);
    }

    private UUID ensureAccount(String code, String name, String type) {
        UUID id = UUID.randomUUID();
        jdbcTemplate.update(
                """
                INSERT INTO accounts (id, code, name, account_type, currency, balance_paise, version)
                VALUES (?, ?, ?, ?, 'INR', 0, 0)
                """,
                id, code, name, type
        );
        return id;
    }

    private void insertJournalEntry(UUID id, String referenceId, String description) {
        jdbcTemplate.update(
                """
                INSERT INTO journal_entries (id, reference_id, description, entry_type, status, created_by)
                VALUES (?, ?, ?, 'PAYMENT', 'POSTED', 'test-suite')
                """,
                id, referenceId, description
        );
    }

    private void insertPosting(UUID journalEntryId, UUID accountId, String direction, long amountPaise) {
        jdbcTemplate.update(
                """
                INSERT INTO journal_postings (id, journal_entry_id, account_id, direction, amount_paise)
                VALUES (?, ?, ?, ?, ?)
                """,
                UUID.randomUUID(), journalEntryId, accountId, direction, amountPaise
        );
    }
}
