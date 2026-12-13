package com.ledgerguard;

import tools.jackson.databind.ObjectMapper;
import com.ledgerguard.ingestion.DemoSeedResponse;
import com.ledgerguard.ledger.AccountView;
import com.ledgerguard.ledger.LedgerFacade;
import com.ledgerguard.shared.DevJwtMintResponse;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Testcontainers
class OpsCommandCenterApiIT {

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
    void mintsDevTokensSeedsDemoIdempotentlyListsPaginatedViewsAndEnforcesRbac() throws Exception {
        // 1. Dev token minting for OPS_MAKER, OPS_CHECKER, INGESTION + invalid role rejection
        DevJwtMintResponse makerJwt = mintDevToken("ops.alice", "OPS_MAKER");
        DevJwtMintResponse checkerJwt = mintDevToken("lead.bob", "OPS_CHECKER");
        DevJwtMintResponse ingestionJwt = mintDevToken("svc.ingestion", "INGESTION");

        assertThat(makerJwt.token()).isNotBlank();
        assertThat(checkerJwt.token()).isNotBlank();
        assertThat(ingestionJwt.token()).isNotBlank();

        mockMvc.perform(post("/api/v1/dev/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "username": "attacker",
                                  "roles": ["SUPER_HACKER"]
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));

        // 2. Idempotent demo seeding
        MvcResult firstSeedRes = mockMvc.perform(post("/api/v1/dev/seed-demo"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.alreadySeeded").value(false))
                .andReturn();

        DemoSeedResponse firstSeed = objectMapper.readValue(
                firstSeedRes.getResponse().getContentAsString(),
                DemoSeedResponse.class
        );
        assertThat(firstSeed.accounts()).containsOnlyKeys(
                "DEMO_SETTLEMENT_CLEARING",
                "DEMO_GATEWAY_FEE_EXPENSE",
                "DEMO_GST_INPUT_CREDIT",
                "DEMO_MERCHANT_PAYABLE",
                "SUSPENSE-CLEARING"
        );
        assertThat(firstSeed.seededPaymentRefs()).containsExactly("RZP_TXN_901", "RZP_TXN_902", "RZP_TXN_903");
        assertThat(firstSeed.sampleRazorpayCsv()).contains("RZP_TXN_901").contains("RZP_TXN_902").contains("RZP_TXN_999");

        MvcResult secondSeedRes = mockMvc.perform(post("/api/v1/dev/seed-demo"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.alreadySeeded").value(true))
                .andReturn();

        DemoSeedResponse secondSeed = objectMapper.readValue(
                secondSeedRes.getResponse().getContentAsString(),
                DemoSeedResponse.class
        );
        assertThat(secondSeed.accounts()).isEqualTo(firstSeed.accounts());

        AccountView clearing = ledgerFacade.getAccount(firstSeed.accounts().get("DEMO_SETTLEMENT_CLEARING"));
        AccountView merchant = ledgerFacade.getAccount(firstSeed.accounts().get("DEMO_MERCHANT_PAYABLE"));
        assertThat(clearing.balancePaise()).isEqualTo(85_000L);
        assertThat(merchant.balancePaise()).isEqualTo(85_000L);

        Integer demoAuditCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM audit_chain_events WHERE actor_id = 'demo.seeder'",
                Integer.class
        );
        assertThat(demoAuditCount).isGreaterThanOrEqualTo(7);

        String makerBearer = "Bearer " + makerJwt.token();
        String ingestionBearer = "Bearer " + ingestionJwt.token();

        // Upload seeded Razorpay CSV using minted OPS_MAKER JWT so batches & breaks listings have data
        MockMultipartFile csvFile = new MockMultipartFile(
                "file",
                "razorpay_demo.csv",
                "text/csv",
                firstSeed.sampleRazorpayCsv().getBytes(StandardCharsets.UTF_8)
        );
        mockMvc.perform(multipart("/api/v1/reconciliation/batches/upload")
                        .file(csvFile)
                        .header(HttpHeaders.AUTHORIZATION, makerBearer)
                        .param("batchReference", "BATCH-DEMO-" + UUID.randomUUID().toString().substring(0, 6))
                        .param("sourceProvider", "RAZORPAY_SETTLEMENT"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.totalRows").value(3));

        // 3. Verify all paginated GET endpoints return 200 OK with expected Page structure
        mockMvc.perform(get("/api/v1/accounts")
                        .header(HttpHeaders.AUTHORIZATION, makerBearer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(5))
                .andExpect(jsonPath("$.totalElements").value(5));

        mockMvc.perform(get("/api/v1/journals")
                        .header(HttpHeaders.AUTHORIZATION, makerBearer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(3))
                .andExpect(jsonPath("$.totalElements").value(3));

        mockMvc.perform(get("/api/v1/reconciliation/batches")
                        .header(HttpHeaders.AUTHORIZATION, makerBearer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(1))
                .andExpect(jsonPath("$.totalElements").value(1));

        mockMvc.perform(get("/api/v1/reconciliation/breaks")
                        .header(HttpHeaders.AUTHORIZATION, makerBearer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(1))
                .andExpect(jsonPath("$.totalElements").value(1));

        mockMvc.perform(get("/api/v1/approvals")
                        .header(HttpHeaders.AUTHORIZATION, makerBearer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content").isArray())
                .andExpect(jsonPath("$.totalElements").value(0));

        // 4. Verify RBAC enforcement (401 unauthenticated, 403 cross-role denial)
        mockMvc.perform(get("/api/v1/accounts"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(multipart("/api/v1/reconciliation/batches/upload")
                        .file(csvFile)
                        .header(HttpHeaders.AUTHORIZATION, ingestionBearer)
                        .param("batchReference", "BATCH-UNAUTH-" + UUID.randomUUID())
                        .param("sourceProvider", "RAZORPAY_SETTLEMENT"))
                .andExpect(status().isForbidden());

        mockMvc.perform(post("/api/v1/outbox/dead-letters/{eventId}/replay", UUID.randomUUID())
                        .header(HttpHeaders.AUTHORIZATION, makerBearer))
                .andExpect(status().isForbidden());
    }

    private DevJwtMintResponse mintDevToken(String username, String role) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/dev/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "username": "%s",
                                  "roles": ["%s"]
                                }
                                """.formatted(username, role)))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readValue(result.getResponse().getContentAsString(), DevJwtMintResponse.class);
    }
}
