package com.ledgerguard;

import com.ledgerguard.ledger.AccountType;
import com.ledgerguard.ledger.AccountView;
import com.ledgerguard.ledger.EntryType;
import com.ledgerguard.ledger.LedgerFacade;
import com.ledgerguard.ledger.PostJournalCommand;
import com.ledgerguard.ledger.PostingCommand;
import com.ledgerguard.ledger.PostingDirection;
import com.ledgerguard.reconciliation.ReconciliationFacade;
import com.ledgerguard.reconciliation.SettlementBatchItemInput;
import com.ledgerguard.triage.BreakTriageProposalView;
import com.ledgerguard.triage.TriageFacade;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.time.temporal.ChronoUnit;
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
class AuditChainTamperIT {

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
    private LedgerFacade ledgerFacade;

    @Autowired
    private ReconciliationFacade reconciliationFacade;

    @Autowired
    private TriageFacade triageFacade;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Test
    void enforcesJwtRbacPreventsOperatorSpoofingAndDetectsAuditChainTampering() throws Exception {
        String ingestionBearer = TestJwtFactory.bearer("svc.ingestion", "INGESTION");
        String makerBearer = TestJwtFactory.bearer("ops.alice", "OPS_MAKER");
        String checkerBearer = TestJwtFactory.bearer("lead.bob", "OPS_CHECKER");
        String auditorBearer = TestJwtFactory.bearer("sec.auditor", "AUDITOR");

        // 1. Unauthenticated and expired JWT requests -> 401 Unauthorized
        mockMvc.perform(get("/api/v1/audit/verify-integrity"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(get("/api/v1/audit/verify-integrity")
                        .header("Authorization", TestJwtFactory.expiredBearer("sec.auditor", "AUDITOR")))
                .andExpect(status().isUnauthorized());

        // 2. RBAC blocks unauthorized roles -> 403 Forbidden (INGESTION cannot create accounts)
        mockMvc.perform(post("/api/v1/accounts")
                        .header("Authorization", ingestionBearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "code": "UNAUTH-ACC",
                                  "name": "Unauthorized",
                                  "accountType": "ASSET",
                                  "currency": "INR"
                                }
                                """))
                .andExpect(status().isForbidden());

        mockMvc.perform(get("/api/v1/audit/verify-integrity")
                        .header("Authorization", ingestionBearer))
                .andExpect(status().isForbidden());

        mockMvc.perform(post("/api/v1/approvals/{id}/decision", UUID.randomUUID())
                        .header("Authorization", makerBearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "decision": "APPROVE",
                                  "checkerComment": "Maker trying to act as Checker"
                                }
                                """))
                .andExpect(status().isForbidden());

        // 3. Seed real ledger, reconciliation, and triage events via authorized paths
        mockMvc.perform(post("/api/v1/accounts")
                        .header("Authorization", makerBearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "code": "DEMO_SETTLEMENT_CLEARING",
                                  "name": "Audit Gateway Asset",
                                  "accountType": "ASSET",
                                  "currency": "INR"
                                }
                                """))
                .andExpect(status().isCreated());

        AccountView gatewayAsset = ledgerFacade.listAccounts().stream()
                .filter(a -> "DEMO_SETTLEMENT_CLEARING".equals(a.code()))
                .findFirst()
                .orElseThrow();
        AccountView feeExpense = ledgerFacade.createAccount(
                "DEMO_GATEWAY_FEE_EXPENSE", "Gateway Fees", AccountType.EXPENSE, "INR");
        AccountView suspense = ledgerFacade.createAccount("AUD-SUSP-01", "Suspense", AccountType.LIABILITY, "INR");

        var pay = ledgerFacade.postJournalEntry(new PostJournalCommand(
                "PAY-AUD-1",
                "Audit test payment",
                EntryType.PAYMENT,
                "svc.ingestion",
                List.of(
                        new PostingCommand(gatewayAsset.id(), PostingDirection.DEBIT, 100_000L),
                        new PostingCommand(suspense.id(), PostingDirection.CREDIT, 100_000L)
                )
        ));

        var batch = reconciliationFacade.processJsonBatch(
                "BATCH-AUD-1",
                "HDFC_NODAL",
                null,
                List.of(new SettlementBatchItemInput(
                        "PAY-AUD-1",
                        90_000L,
                        0L,
                        "INR",
                        pay.createdAt().plus(1, ChronoUnit.HOURS),
                        "PG/SHORT/PAY-AUD-1"
                )),
                "ops.alice"
        );
        BreakTriageProposalView proposal = triageFacade.triageBreak(batch.breaks().get(0).id());

        // 4. Operator spoofing in Maker-Checker is rejected with 403 Forbidden
        mockMvc.perform(post("/api/v1/approvals")
                        .header("Authorization", makerBearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "proposalId": "%s",
                                  "makerUserId": "lead.bob",
                                  "makerComment": "Spoofing maker identity"
                                }
                                """.formatted(proposal.id())))
                .andExpect(status().isForbidden());

        // Valid Maker submission (matching JWT sub ops.alice)
        String approvalBody = mockMvc.perform(post("/api/v1/approvals")
                        .header("Authorization", makerBearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "proposalId": "%s",
                                  "makerUserId": "ops.alice",
                                  "makerComment": "Valid maker submission"
                                }
                                """.formatted(proposal.id())))
                .andExpect(status().isCreated())
                .andReturn()
                .getResponse()
                .getContentAsString();

        String approvalId = new tools.jackson.databind.ObjectMapper()
                .readTree(approvalBody)
                .get("id")
                .asText();

        // Checker spoofing (lead.bob trying to pass ops.alice as checkerUserId) -> 403 Forbidden
        mockMvc.perform(post("/api/v1/approvals/{id}/decision", approvalId)
                        .header("Authorization", checkerBearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "checkerUserId": "ops.alice",
                                  "decision": "APPROVE",
                                  "checkerComment": "Spoofing checker identity"
                                }
                                """))
                .andExpect(status().isForbidden());

        // 5. Auditor inspects paginated audit events and verifies intact chain (3 accounts + 1 payment + 1 batch + 1 triage + 1 approval = 7)
        mockMvc.perform(get("/api/v1/audit/events")
                        .header("Authorization", auditorBearer)
                        .param("page", "0")
                        .param("size", "10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(7));

        mockMvc.perform(get("/api/v1/audit/verify-integrity")
                        .header("Authorization", auditorBearer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.valid").value(true))
                .andExpect(jsonPath("$.verifiedCount").value(7))
                .andExpect(jsonPath("$.status").value("CHAIN_VALID"));

        mockMvc.perform(get("/api/v1/audit/summary")
                        .header("Authorization", auditorBearer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalAccounts").value(3))
                .andExpect(jsonPath("$.totalAssetBalancePaise").value(100_000L))
                .andExpect(jsonPath("$.totalLiabilityBalancePaise").value(100_000L))
                .andExpect(jsonPath("$.accountingEquationBalanced").value(true))
                .andExpect(jsonPath("$.totalChainEvents").value(7))
                .andExpect(jsonPath("$.chainIntegrityValid").value(true));

        // 6. Direct SQL UPDATE and TRUNCATE (even with legacy audit_test_bypass GUC) are rejected by V11 triggers
        assertThatThrownBy(() -> jdbcTemplate.update(
                "UPDATE audit_chain_events SET actor_id = 'tampered.actor' WHERE sequence_number = 2"
        )).isInstanceOf(DataAccessException.class);

        assertThatThrownBy(() -> jdbcTemplate.execute(
                "TRUNCATE TABLE audit_chain_events"
        )).isInstanceOf(DataAccessException.class);

        TransactionTemplate txTemplate = new TransactionTemplate(transactionManager);
        assertThatThrownBy(() -> txTemplate.executeWithoutResult(status -> {
            jdbcTemplate.execute("SET LOCAL ledgerguard.audit_test_bypass = 'true'");
            jdbcTemplate.update(
                    "UPDATE audit_chain_events SET actor_id = 'tampered.actor' WHERE sequence_number = 2"
            );
        })).isInstanceOf(DataAccessException.class);

        // 7. Out-of-band storage corruption at sequence #2 (simulated with explicit DBA trigger disable/enable) is caught by /verify-integrity
        txTemplate.executeWithoutResult(status -> {
            jdbcTemplate.execute("ALTER TABLE audit_chain_events DISABLE TRIGGER trg_prevent_audit_chain_mutation");
            try {
                int updated = jdbcTemplate.update(
                        "UPDATE audit_chain_events SET actor_id = 'tampered.actor' WHERE sequence_number = 2"
                );
                assertThat(updated).isEqualTo(1);
            } finally {
                jdbcTemplate.execute("ALTER TABLE audit_chain_events ENABLE TRIGGER trg_prevent_audit_chain_mutation");
            }
        });

        mockMvc.perform(get("/api/v1/audit/verify-integrity")
                        .header("Authorization", auditorBearer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.valid").value(false))
                .andExpect(jsonPath("$.firstCorruptedSequence").value(2))
                .andExpect(jsonPath("$.status").value("CHAIN_COMPROMISED"));
    }
}
