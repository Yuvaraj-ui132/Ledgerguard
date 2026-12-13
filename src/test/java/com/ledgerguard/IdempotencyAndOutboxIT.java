package com.ledgerguard;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.ledgerguard.ledger.AccountType;
import com.ledgerguard.ledger.AccountView;
import com.ledgerguard.ledger.EntryType;
import com.ledgerguard.ledger.InsufficientFundsException;
import com.ledgerguard.ledger.LedgerFacade;
import com.ledgerguard.ledger.PostJournalCommand;
import com.ledgerguard.ledger.PostingCommand;
import com.ledgerguard.ledger.PostingDirection;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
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

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Testcontainers
class IdempotencyAndOutboxIT {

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
    void postsJournalIdempotentlyAndEnqueuesPendingOutboxEvent() throws Exception {
        AccountView gatewayAsset = ledgerFacade.createAccount(
                "ASSET-GW-" + UUID.randomUUID().toString().substring(0, 8),
                "Gateway Receivable",
                AccountType.ASSET,
                "INR"
        );
        AccountView merchantLiability = ledgerFacade.createAccount(
                "LIAB-MERCH-" + UUID.randomUUID().toString().substring(0, 8),
                "Merchant Payable",
                AccountType.LIABILITY,
                "INR"
        );

        String idempotencyKey = "idem-" + UUID.randomUUID();
        String refId = "PAY-" + UUID.randomUUID();
        String payload = """
                {
                  "referenceId": "%s",
                  "description": "UPI payment capture",
                  "entryType": "PAYMENT",
                  "postings": [
                    { "accountId": "%s", "direction": "DEBIT", "amountPaise": 50000 },
                    { "accountId": "%s", "direction": "CREDIT", "amountPaise": 50000 }
                  ]
                }
                """.formatted(refId, gatewayAsset.id(), merchantLiability.id());

        // 1. Initial POST creates journal entry, updates balances, and enqueues 1 PENDING outbox row.
        String ingestionBearer = TestJwtFactory.bearer("svc.ingestion", "INGESTION");
        MvcResult firstResult = mockMvc.perform(post("/api/v1/journals")
                        .header("Authorization", ingestionBearer)
                        .header("Idempotency-Key", idempotencyKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.referenceId").value(refId))
                .andReturn();

        JsonNode firstBody = objectMapper.readTree(firstResult.getResponse().getContentAsString());
        UUID journalEntryId = UUID.fromString(firstBody.get("journalEntryId").asText());

        assertThat(ledgerFacade.getAccount(gatewayAsset.id()).balancePaise()).isEqualTo(50_000L);
        assertThat(ledgerFacade.getAccount(merchantLiability.id()).balancePaise()).isEqualTo(50_000L);

        Integer outboxCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM outbox_events WHERE aggregate_id = ? AND status = 'PENDING'",
                Integer.class,
                journalEntryId
        );
        assertThat(outboxCount).isEqualTo(1);

        Integer journalCountBeforeReplay = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM journal_entries",
                Integer.class
        );

        // 2. Replay with identical key and semantically identical payload returns exact 201 response without side effects.
        String reorderedPayload = """
                {
                  "entryType": "PAYMENT",
                  "description": "UPI payment capture",
                  "postings": [
                    { "amountPaise": 50000, "direction": "DEBIT", "accountId": "%s" },
                    { "amountPaise": 50000, "direction": "CREDIT", "accountId": "%s" }
                  ],
                  "referenceId": "%s"
                }
                """.formatted(gatewayAsset.id(), merchantLiability.id(), refId);

        MvcResult replayResult = mockMvc.perform(post("/api/v1/journals")
                        .header("Authorization", ingestionBearer)
                        .header("Idempotency-Key", idempotencyKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(reorderedPayload))
                .andExpect(status().isCreated())
                .andReturn();

        JsonNode replayBody = objectMapper.readTree(replayResult.getResponse().getContentAsString());
        assertThat(replayBody).isEqualTo(firstBody);
        assertThat(ledgerFacade.getAccount(gatewayAsset.id()).balancePaise()).isEqualTo(50_000L);
        assertThat(ledgerFacade.getAccount(merchantLiability.id()).balancePaise()).isEqualTo(50_000L);

        Integer journalCountAfterReplay = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM journal_entries",
                Integer.class
        );
        assertThat(journalCountAfterReplay).isEqualTo(journalCountBeforeReplay);

        // 3. Reusing the same Idempotency-Key with a modified amountPaise returns 409 Conflict.
        String mutatedPayload = """
                {
                  "referenceId": "%s",
                  "description": "UPI payment capture",
                  "entryType": "PAYMENT",
                  "postings": [
                    { "accountId": "%s", "direction": "DEBIT", "amountPaise": 75000 },
                    { "accountId": "%s", "direction": "CREDIT", "amountPaise": 75000 }
                  ]
                }
                """.formatted(refId, gatewayAsset.id(), merchantLiability.id());

        mockMvc.perform(post("/api/v1/journals")
                        .header("Authorization", ingestionBearer)
                        .header("Idempotency-Key", idempotencyKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mutatedPayload))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value(409));

        assertThat(ledgerFacade.getAccount(gatewayAsset.id()).balancePaise()).isEqualTo(50_000L);
        assertThat(ledgerFacade.getAccount(merchantLiability.id()).balancePaise()).isEqualTo(50_000L);
    }

    @Test
    void enforcesOverdraftGuardAndPaymentEndpoint() throws Exception {
        AccountView assetAccount = ledgerFacade.createAccount(
                "ASSET-OV-" + UUID.randomUUID().toString().substring(0, 8),
                "Cash Account",
                AccountType.ASSET,
                "INR"
        );
        AccountView clearingAccount = ledgerFacade.createAccount(
                "CLR-OV-" + UUID.randomUUID().toString().substring(0, 8),
                "Gateway Clearing",
                AccountType.LIABILITY,
                "INR"
        );

        // PAYMENT cannot debit a LIABILITY account (422 BusinessRuleViolationException)
        String invalidPaymentDebitPayload = """
                {
                  "referenceId": "OV-%s",
                  "description": "Attempt disallowed LIABILITY debit in PAYMENT",
                  "entryType": "PAYMENT",
                  "postings": [
                    { "accountId": "%s", "direction": "DEBIT", "amountPaise": 10000 },
                    { "accountId": "%s", "direction": "CREDIT", "amountPaise": 10000 }
                  ]
                }
                """.formatted(UUID.randomUUID(), clearingAccount.id(), assetAccount.id());

        String ingestionBearer = TestJwtFactory.bearer("svc.ingestion", "INGESTION");
        mockMvc.perform(post("/api/v1/journals")
                        .header("Authorization", ingestionBearer)
                        .header("Idempotency-Key", "ov-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(invalidPaymentDebitPayload))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.status").value(422));

        // Direct adjustment crediting zero-balance ASSET (allowOverdraft=false) enforces overdraft guard
        assertThatThrownBy(() -> ledgerFacade.postJournalEntry(new PostJournalCommand(
                "OV-ADJ-" + UUID.randomUUID(),
                "Attempt overdraft on zero-balance asset",
                EntryType.ADJUSTMENT,
                "admin.dave",
                List.of(
                        new PostingCommand(clearingAccount.id(), PostingDirection.DEBIT, 10_000L),
                        new PostingCommand(assetAccount.id(), PostingDirection.CREDIT, 10_000L)
                )
        ))).isInstanceOf(InsufficientFundsException.class);

        // Now capture a valid payment using /api/v1/payments
        AccountView merchantAccount = ledgerFacade.createAccount(
                "MERCH-PAY-" + UUID.randomUUID().toString().substring(0, 8),
                "Merchant Settlement",
                AccountType.LIABILITY,
                "INR"
        );
        String paymentPayload = """
                {
                  "referenceId": "CAP-%s",
                  "sourceAccountId": "%s",
                  "clearingAccountId": "%s",
                  "amountPaise": 50000,
                  "description": "Card payment capture"
                }
                """.formatted(UUID.randomUUID(), merchantAccount.id(), assetAccount.id());

        mockMvc.perform(post("/api/v1/payments")
                        .header("Authorization", ingestionBearer)
                        .header("Idempotency-Key", "pay-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(paymentPayload))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.entryType").value("PAYMENT"));

        assertThat(ledgerFacade.getAccount(assetAccount.id()).balancePaise()).isEqualTo(50_000L);
        assertThat(ledgerFacade.getAccount(merchantAccount.id()).balancePaise()).isEqualTo(50_000L);
    }
}
