package com.ledgerguard;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ledgerguard.ledger.AccountType;
import com.ledgerguard.ledger.AccountView;
import com.ledgerguard.ledger.EntryType;
import com.ledgerguard.ledger.JournalEntryResponse;
import com.ledgerguard.ledger.LedgerFacade;
import com.ledgerguard.ledger.PostJournalCommand;
import com.ledgerguard.ledger.PostedJournalResult;
import com.ledgerguard.ledger.PostingCommand;
import com.ledgerguard.ledger.PostingDirection;
import com.ledgerguard.shared.ConflictException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Testcontainers
class JournalReversalIT {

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
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private LedgerFacade ledgerFacade;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void reversesJournalAtomicallyEnforcesGuardsAndRejectsUnauthorizedRoles() throws Exception {
        String ingestionBearer = TestJwtFactory.bearer("svc.ingestion", "INGESTION");
        String makerBearer = TestJwtFactory.bearer("ops.alice", "OPS_MAKER");
        String checkerBearer = TestJwtFactory.bearer("lead.bob", "OPS_CHECKER");
        String auditorBearer = TestJwtFactory.bearer("sec.auditor", "AUDITOR");

        AccountView gatewayAsset = ledgerFacade.createAccount(
                "REV-GW-" + UUID.randomUUID().toString().substring(0, 8),
                "Gateway Receivable",
                AccountType.ASSET,
                "INR"
        );
        AccountView merchantLiability = ledgerFacade.createAccount(
                "REV-MERCH-" + UUID.randomUUID().toString().substring(0, 8),
                "Merchant Payable",
                AccountType.LIABILITY,
                "INR"
        );

        PostedJournalResult original = ledgerFacade.postJournalEntry(new PostJournalCommand(
                "PAY-REV-100",
                "Original customer payment",
                EntryType.PAYMENT,
                "svc.ingestion",
                List.of(
                        new PostingCommand(gatewayAsset.id(), PostingDirection.DEBIT, 50_000L),
                        new PostingCommand(merchantLiability.id(), PostingDirection.CREDIT, 50_000L)
                )
        ));
        assertThat(ledgerFacade.getAccount(gatewayAsset.id()).balancePaise()).isEqualTo(50_000L);
        assertThat(ledgerFacade.getAccount(merchantLiability.id()).balancePaise()).isEqualTo(50_000L);

        // Unauthorized roles (OPS_MAKER and INGESTION) -> 403 Forbidden
        mockMvc.perform(post("/api/v1/journals/{journalId}/reverse", original.journalEntryId())
                        .header("Authorization", makerBearer)
                        .header("Idempotency-Key", "rev-unauth-maker-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                { "reason": "Unauthorized maker attempt" }
                                """))
                .andExpect(status().isForbidden());

        mockMvc.perform(post("/api/v1/journals/{journalId}/reverse", original.journalEntryId())
                        .header("Authorization", ingestionBearer)
                        .header("Idempotency-Key", "rev-unauth-ing-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                { "reason": "Unauthorized ingestion attempt" }
                                """))
                .andExpect(status().isForbidden());

        // Authorized OPS_CHECKER reversal -> 201 Created, balances return to 0
        String reversalKey = "rev-key-" + UUID.randomUUID();
        MvcResult reversalResult = mockMvc.perform(post("/api/v1/journals/{journalId}/reverse", original.journalEntryId())
                        .header("Authorization", checkerBearer)
                        .header("Idempotency-Key", reversalKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                { "reason": "Customer refund before settlement" }
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.entryType").value("REVERSAL"))
                .andExpect(jsonPath("$.reversedJournalId").value(original.journalEntryId().toString()))
                .andExpect(jsonPath("$.reversalReason").value("Customer refund before settlement"))
                .andReturn();

        JournalEntryResponse reversal = objectMapper.readValue(
                reversalResult.getResponse().getContentAsString(),
                JournalEntryResponse.class
        );
        assertThat(reversal.reversalReason()).isEqualTo("Customer refund before settlement");
        assertThat(ledgerFacade.getAccount(gatewayAsset.id()).balancePaise()).isZero();
        assertThat(ledgerFacade.getAccount(merchantLiability.id()).balancePaise()).isZero();

        String storedReversalReason = jdbcTemplate.queryForObject(
                "SELECT reversal_reason FROM journal_entries WHERE id = ?",
                String.class,
                reversal.journalEntryId()
        );
        assertThat(storedReversalReason).isEqualTo("Customer refund before settlement");

        // Outbox & Audit Chain verification
        Integer outboxCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM outbox_events WHERE aggregate_id = ? AND event_type = 'JournalEntryReversed'",
                Integer.class,
                reversal.journalEntryId()
        );
        assertThat(outboxCount).isEqualTo(1);

        Integer auditCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM audit_chain_events WHERE aggregate_id = ? AND event_type = 'JOURNAL_ENTRY_REVERSED'",
                Integer.class,
                reversal.journalEntryId()
        );
        assertThat(auditCount).isEqualTo(1);

        mockMvc.perform(get("/api/v1/audit/verify-integrity")
                        .header("Authorization", auditorBearer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.valid").value(true));

        // Idempotent replay with same Idempotency-Key -> 201 with identical body
        MvcResult replayResult = mockMvc.perform(post("/api/v1/journals/{journalId}/reverse", original.journalEntryId())
                        .header("Authorization", checkerBearer)
                        .header("Idempotency-Key", reversalKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                { "reason": "Customer refund before settlement" }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        assertThat(objectMapper.readValue(replayResult.getResponse().getContentAsString(), JournalEntryResponse.class))
                .isEqualTo(reversal);

        // Direct LedgerFacade idempotent replay with identical key returns the same response; mutated reason -> 409 Conflict
        JournalEntryResponse directReplay = ledgerFacade.reverseJournal(
                original.journalEntryId(),
                "Customer refund before settlement",
                reversalKey
        );
        assertThat(directReplay).isEqualTo(reversal);

        assertThatThrownBy(() -> ledgerFacade.reverseJournal(
                original.journalEntryId(),
                "Conflicting reversal reason",
                reversalKey
        )).isInstanceOf(ConflictException.class);

        // Second reversal with a NEW Idempotency-Key -> 409 Conflict
        mockMvc.perform(post("/api/v1/journals/{journalId}/reverse", original.journalEntryId())
                        .header("Authorization", checkerBearer)
                        .header("Idempotency-Key", "rev-dup-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                { "reason": "Duplicate reversal attempt" }
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value(409));

        // Reversing a REVERSAL journal itself -> 409 Conflict
        mockMvc.perform(post("/api/v1/journals/{journalId}/reverse", reversal.journalEntryId())
                        .header("Authorization", checkerBearer)
                        .header("Idempotency-Key", "rev-of-rev-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                { "reason": "Attempt to reverse a reversal" }
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value(409));
    }

    @Test
    void rejectsReversalWhenAssetAccountLacksFunds() throws Exception {
        String checkerBearer = TestJwtFactory.bearer("lead.bob", "OPS_CHECKER");

        AccountView cashAsset = ledgerFacade.createAccount(
                "REV-CASH-" + UUID.randomUUID().toString().substring(0, 8),
                "Cash Pool",
                AccountType.ASSET,
                "INR"
        );
        AccountView payoutSink = ledgerFacade.createAccount(
                "REV-SINK-" + UUID.randomUUID().toString().substring(0, 8),
                "Settlement Out",
                AccountType.EXPENSE,
                "INR"
        );
        AccountView customerLiability = ledgerFacade.createAccount(
                "REV-CUST-" + UUID.randomUUID().toString().substring(0, 8),
                "Customer Balance",
                AccountType.LIABILITY,
                "INR"
        );

        PostedJournalResult deposit = ledgerFacade.postJournalEntry(new PostJournalCommand(
                "PAY-DEP-" + UUID.randomUUID(),
                "Deposit 500",
                EntryType.PAYMENT,
                "svc.ingestion",
                List.of(
                        new PostingCommand(cashAsset.id(), PostingDirection.DEBIT, 50_000L),
                        new PostingCommand(customerLiability.id(), PostingDirection.CREDIT, 50_000L)
                )
        ));

        // Spend 40_000 out of cashAsset, leaving 10_000
        ledgerFacade.postJournalEntry(new PostJournalCommand(
                "PAY-OUT-" + UUID.randomUUID(),
                "Spend 400",
                EntryType.FEE,
                "svc.ingestion",
                List.of(
                        new PostingCommand(payoutSink.id(), PostingDirection.DEBIT, 40_000L),
                        new PostingCommand(cashAsset.id(), PostingDirection.CREDIT, 40_000L)
                )
        ));
        assertThat(ledgerFacade.getAccount(cashAsset.id()).balancePaise()).isEqualTo(10_000L);

        // Reversing deposit (50_000) would drive cashAsset to -40_000 -> 422 Unprocessable Entity
        mockMvc.perform(post("/api/v1/journals/{journalId}/reverse", deposit.journalEntryId())
                        .header("Authorization", checkerBearer)
                        .header("Idempotency-Key", "rev-nsf-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                { "reason": "Insufficient funds reversal test" }
                                """))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.status").value(422));

        assertThat(ledgerFacade.getAccount(cashAsset.id()).balancePaise()).isEqualTo(10_000L);
    }
}
