package com.ledgerguard;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.ledgerguard.audit.AuditRecorder;
import com.ledgerguard.ledger.EntryType;
import com.ledgerguard.ledger.LedgerFacade;
import com.ledgerguard.ledger.PostJournalCommand;
import com.ledgerguard.ledger.PostedJournalResult;
import com.ledgerguard.outbox.OutboxPublisher;
import com.ledgerguard.reconciliation.BreakReason;
import com.ledgerguard.reconciliation.BreakStatus;
import com.ledgerguard.reconciliation.ReconciliationBreakView;
import com.ledgerguard.reconciliation.ReconciliationFacade;
import com.ledgerguard.shared.AuditHelper;
import com.ledgerguard.shared.CorrelationIdFilter;
import com.ledgerguard.shared.GlobalExceptionHandler;
import com.ledgerguard.shared.JwtTokenService;
import com.ledgerguard.shared.LedgerGuardMetrics;
import com.ledgerguard.shared.SecurityConfig;
import com.ledgerguard.triage.BreakMemoryRecorder;
import com.ledgerguard.triage.BreakTriageProposalView;
import com.ledgerguard.triage.GuardrailStatus;
import com.ledgerguard.triage.ProposedAction;
import com.ledgerguard.triage.TriageFacade;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.beans.factory.support.BeanDefinitionRegistryPostProcessor;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.context.junit.jupiter.web.SpringJUnitWebConfig;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.lang.reflect.Constructor;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringJUnitWebConfig(classes = EndToEndLifecycleRegressionTest.TestConfig.class)
class EndToEndLifecycleRegressionTest {

    @Autowired
    private WebApplicationContext context;

    @Autowired
    private JwtTokenService jwtTokenService;

    @Autowired
    private CorrelationIdFilter correlationIdFilter;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private LedgerFacade ledgerFacade;

    @Autowired
    private TriageFacade triageFacade;

    @Autowired
    private ReconciliationFacade reconciliationFacade;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(context)
                .addFilters(correlationIdFilter)
                .apply(springSecurity())
                .build();
    }

    @Test
    void enforcesFailClosedJwtSecretsAndOptInCorsPolicies() {
        MockEnvironment cloudEnv = new MockEnvironment().withProperty("dummy", "1");
        cloudEnv.setActiveProfiles("cloud");

        assertThatThrownBy(() -> new JwtTokenService("", "ledgerguard", objectMapper, cloudEnv))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("at least 32 bytes");

        assertThatThrownBy(() -> new JwtTokenService(
                "ledgerguard-dev-hmac-sha256-secret-key-min-32-bytes",
                "ledgerguard",
                objectMapper,
                cloudEnv
        ))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("placeholder");

        MockEnvironment prodEnv = new MockEnvironment();
        prodEnv.setActiveProfiles("prod");
        assertThatThrownBy(() -> new JwtTokenService("short-secret", "ledgerguard", objectMapper, prodEnv))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void verifiesCompleteSecurityIdempotencyAndFourEyesLifecycleEndToEnd() throws Exception {
        UUID sourceAccountId = UUID.randomUUID();
        UUID clearingAccountId = UUID.randomUUID();
        UUID proposalId = UUID.randomUUID();
        UUID breakId = UUID.randomUUID();

        AtomicInteger journalPostCount = new AtomicInteger(0);
        when(ledgerFacade.postJournalEntry(any(PostJournalCommand.class))).thenAnswer(inv -> {
            journalPostCount.incrementAndGet();
            PostJournalCommand cmd = inv.getArgument(0);
            return new PostedJournalResult(
                    UUID.randomUUID(),
                    cmd.referenceId(),
                    cmd.entryType(),
                    Instant.now(),
                    List.of()
            );
        });

        JsonNode emptyEvidence = objectMapper.createObjectNode();
        when(triageFacade.findProposalById(proposalId)).thenReturn(Optional.of(new BreakTriageProposalView(
                proposalId,
                breakId,
                ProposedAction.POST_FEE_ADJUSTMENT,
                clearingAccountId,
                sourceAccountId,
                590L,
                new BigDecimal("0.9400"),
                "Verified gateway MDR + 18% GST fee shortfall",
                emptyEvidence,
                GuardrailStatus.PASSED,
                "All deterministic policy guardrails passed",
                "deterministic-v1",
                "v1",
                8,
                Instant.now()
        )));
        when(reconciliationFacade.getBreak(breakId)).thenReturn(new ReconciliationBreakView(
                breakId,
                UUID.randomUUID(),
                UUID.randomUUID(),
                "RAZORPAY",
                "RZP_E2E_001",
                24_410L,
                590L,
                "INR",
                Instant.now(),
                "MDR+GST",
                UUID.randomUUID(),
                BreakReason.AMOUNT_MISMATCH_BEYOND_TOLERANCE,
                -590L,
                BreakStatus.RESOLVED,
                Instant.now(),
                Instant.now()
        ));

        String ingestionToken = jwtTokenService.issueToken("svc.ingestion", List.of("INGESTION"), 3600L);
        String makerToken = jwtTokenService.issueToken("ops.alice", List.of("OPS_MAKER"), 3600L);
        String aliceDualToken = jwtTokenService.issueToken("ops.alice", List.of("OPS_MAKER", "OPS_CHECKER"), 3600L);
        String checkerToken = jwtTokenService.issueToken("lead.bob", List.of("OPS_CHECKER"), 3600L);

        // 1. Unauthenticated access rejected (401) + security headers + opt-in CORS (no wildcard)
        mockMvc.perform(get("/api/v1/outbox/dead-letters")
                        .header(CorrelationIdFilter.CORRELATION_ID_HEADER, "e2e-step1-401"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string(CorrelationIdFilter.CORRELATION_ID_HEADER, "e2e-step1-401"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("X-Frame-Options", "DENY"))
                .andExpect(header().string("Referrer-Policy", "no-referrer"))
                .andExpect(header().doesNotExist(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN));

        mockMvc.perform(options("/api/v1/payments")
                        .header(HttpHeaders.ORIGIN, "https://untrusted.example")
                        .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "POST"))
                .andExpect(status().isForbidden())
                .andExpect(header().doesNotExist(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN));

        // OPS_MAKER blocked from ADMIN and OPS_CHECKER endpoints (403)
        mockMvc.perform(get("/api/v1/outbox/dead-letters")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + makerToken)
                        .header(CorrelationIdFilter.CORRELATION_ID_HEADER, "e2e-step1-admin-403"))
                .andExpect(status().isForbidden())
                .andExpect(header().string(CorrelationIdFilter.CORRELATION_ID_HEADER, "e2e-step1-admin-403"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("X-Frame-Options", "DENY"));

        mockMvc.perform(post("/api/v1/approvals/{id}/decision", UUID.randomUUID())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + makerToken)
                        .header(CorrelationIdFilter.CORRELATION_ID_HEADER, "e2e-step1-chk-403")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "decision": "APPROVE",
                                  "checkerComment": "Unauthorized role attempt"
                                }
                                """))
                .andExpect(status().isForbidden())
                .andExpect(header().string(CorrelationIdFilter.CORRELATION_ID_HEADER, "e2e-step1-chk-403"));

        // 2. Payment capture (201), exact replay (cached 201 without duplicate post), conflicting payload (409)
        String paymentPayload = """
                {
                  "referenceId": "RZP_E2E_PAY_01",
                  "sourceAccountId": "%s",
                  "clearingAccountId": "%s",
                  "amountPaise": 25000,
                  "description": "E2E regression payment capture"
                }
                """.formatted(sourceAccountId, clearingAccountId);

        MvcResult firstCapture = mockMvc.perform(post("/api/v1/payments")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ingestionToken)
                        .header("Idempotency-Key", "e2e-idem-pay-01")
                        .header(CorrelationIdFilter.CORRELATION_ID_HEADER, "e2e-step2-create")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(paymentPayload))
                .andExpect(status().isCreated())
                .andExpect(header().string(CorrelationIdFilter.CORRELATION_ID_HEADER, "e2e-step2-create"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("X-Frame-Options", "DENY"))
                .andExpect(jsonPath("$.referenceId").value("RZP_E2E_PAY_01"))
                .andReturn();
        assertThat(journalPostCount.get()).isEqualTo(1);

        String firstJournalId = objectMapper.readTree(firstCapture.getResponse().getContentAsString())
                .get("journalEntryId").asText();

        mockMvc.perform(post("/api/v1/payments")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ingestionToken)
                        .header("Idempotency-Key", "e2e-idem-pay-01")
                        .header(CorrelationIdFilter.CORRELATION_ID_HEADER, "e2e-step2-replay")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(paymentPayload))
                .andExpect(status().isCreated())
                .andExpect(header().string(CorrelationIdFilter.CORRELATION_ID_HEADER, "e2e-step2-replay"))
                .andExpect(jsonPath("$.journalEntryId").value(firstJournalId));
        assertThat(journalPostCount.get()).isEqualTo(1);

        String mutatedPayload = """
                {
                  "referenceId": "RZP_E2E_PAY_01",
                  "sourceAccountId": "%s",
                  "clearingAccountId": "%s",
                  "amountPaise": 25999,
                  "description": "E2E regression payment capture"
                }
                """.formatted(sourceAccountId, clearingAccountId);

        mockMvc.perform(post("/api/v1/payments")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ingestionToken)
                        .header("Idempotency-Key", "e2e-idem-pay-01")
                        .header(CorrelationIdFilter.CORRELATION_ID_HEADER, "e2e-step2-conflict")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mutatedPayload))
                .andExpect(status().isConflict())
                .andExpect(header().string(CorrelationIdFilter.CORRELATION_ID_HEADER, "e2e-step2-conflict"))
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.correlationId").value("e2e-step2-conflict"));
        assertThat(journalPostCount.get()).isEqualTo(1);

        // 3. Four-Eyes Maker-Checker enforcement
        MvcResult submitResult = mockMvc.perform(post("/api/v1/approvals")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + makerToken)
                        .header(CorrelationIdFilter.CORRELATION_ID_HEADER, "e2e-step3-submit")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "proposalId": "%s",
                                  "makerComment": "Submitting E2E MDR fee proposal"
                                }
                                """.formatted(proposalId)))
                .andExpect(status().isCreated())
                .andExpect(header().string(CorrelationIdFilter.CORRELATION_ID_HEADER, "e2e-step3-submit"))
                .andExpect(jsonPath("$.status").value("PENDING_CHECKER"))
                .andExpect(jsonPath("$.makerUserId").value("ops.alice"))
                .andReturn();

        String approvalId = objectMapper.readTree(submitResult.getResponse().getContentAsString())
                .get("id").asText();

        // Self-approval blocked (422)
        mockMvc.perform(post("/api/v1/approvals/{id}/decision", approvalId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceDualToken)
                        .header(CorrelationIdFilter.CORRELATION_ID_HEADER, "e2e-step3-self-422")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "decision": "APPROVE",
                                  "checkerComment": "Attempting self approval"
                                }
                                """))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(header().string(CorrelationIdFilter.CORRELATION_ID_HEADER, "e2e-step3-self-422"))
                .andExpect(jsonPath("$.status").value(422))
                .andExpect(jsonPath("$.detail").value("Maker and Checker must be distinct operators"));
        assertThat(journalPostCount.get()).isEqualTo(1);

        // Distinct Checker approves (200) -> posts adjustment journal entry
        mockMvc.perform(post("/api/v1/approvals/{id}/decision", approvalId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + checkerToken)
                        .header(CorrelationIdFilter.CORRELATION_ID_HEADER, "e2e-step3-approve-200")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "decision": "APPROVE",
                                  "checkerComment": "Verified MDR invoice and approved"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(header().string(CorrelationIdFilter.CORRELATION_ID_HEADER, "e2e-step3-approve-200"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("X-Frame-Options", "DENY"))
                .andExpect(header().string("Referrer-Policy", "no-referrer"))
                .andExpect(jsonPath("$.status").value("APPROVED_AND_POSTED"))
                .andExpect(jsonPath("$.checkerUserId").value("lead.bob"))
                .andExpect(jsonPath("$.postedJournalEntryId").isNotEmpty());
        assertThat(journalPostCount.get()).isEqualTo(2);

        // Re-deciding terminal approval returns 409 Conflict
        mockMvc.perform(post("/api/v1/approvals/{id}/decision", approvalId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + checkerToken)
                        .header(CorrelationIdFilter.CORRELATION_ID_HEADER, "e2e-step3-redecide-409")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "decision": "REJECT",
                                  "checkerComment": "Attempting post-approval reversal via decision"
                                }
                                """))
                .andExpect(status().isConflict())
                .andExpect(header().string(CorrelationIdFilter.CORRELATION_ID_HEADER, "e2e-step3-redecide-409"))
                .andExpect(jsonPath("$.status").value(409));
    }

    @Configuration
    @EnableWebMvc
    @Import({SecurityConfig.class, GlobalExceptionHandler.class, CorrelationIdFilter.class})
    @ComponentScan(
            basePackages = {
                    "com.ledgerguard.ingestion",
                    "com.ledgerguard.approval",
                    "com.ledgerguard.outbox"
            },
            useDefaultFilters = false,
            includeFilters = @ComponentScan.Filter(
                    type = FilterType.REGEX,
                    pattern = "com\\.ledgerguard\\.(ingestion\\.(IngestionController|IdempotentIngestionService)|approval\\.(ApprovalController|ApprovalService)|outbox\\.OutboxController)"
            )
    )
    static class TestConfig {

        @Bean
        static BeanDefinitionRegistryPostProcessor packagePrivateInfrastructureStubs() {
            return new BeanDefinitionRegistryPostProcessor() {
                @Override
                public void postProcessBeanDefinitionRegistry(BeanDefinitionRegistry registry) throws BeansException {
                    registerIdempotencyRepo(registry);
                    registerApprovalRepo(registry);
                    registerMockBean(registry, "outboxDeadLetterService", "com.ledgerguard.outbox.OutboxDeadLetterService");
                }

                @Override
                public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) throws BeansException {
                }
            };
        }

        private static void registerIdempotencyRepo(BeanDefinitionRegistry registry) {
            try {
                Class<?> repoClass = Class.forName("com.ledgerguard.ingestion.IdempotencyKeyRepository");
                Class<?> entityClass = Class.forName("com.ledgerguard.ingestion.IdempotencyKeyEntity");
                Constructor<?> ctor = entityClass.getDeclaredConstructor();
                ctor.setAccessible(true);
                Map<String, Object> store = new ConcurrentHashMap<>();

                Object proxy = Proxy.newProxyInstance(
                        repoClass.getClassLoader(),
                        new Class<?>[]{repoClass},
                        (p, method, args) -> {
                            String name = method.getName();
                            if ("insertIfAbsent".equals(name)) {
                                String key = (String) args[0];
                                String hash = (String) args[1];
                                store.computeIfAbsent(key, k -> {
                                    try {
                                        Object entity = ctor.newInstance();
                                        ReflectionTestUtils.setField(entity, "idempotencyKey", key);
                                        ReflectionTestUtils.setField(entity, "requestHash", hash);
                                        ReflectionTestUtils.setField(entity, "createdAt", Instant.now());
                                        return entity;
                                    } catch (Exception ex) {
                                        throw new IllegalStateException(ex);
                                    }
                                });
                                return null;
                            }
                            if ("findByKeyForUpdate".equals(name)) {
                                return Optional.ofNullable(store.get(args[0]));
                            }
                            if ("save".equals(name)) {
                                Object entity = args[0];
                                String key = (String) ReflectionTestUtils.getField(entity, "idempotencyKey");
                                store.put(key, entity);
                                return entity;
                            }
                            return defaultReturn(method.getReturnType());
                        }
                );

                RootBeanDefinition def = new RootBeanDefinition(repoClass);
                def.setInstanceSupplier(() -> proxy);
                registry.registerBeanDefinition("inMemoryIdempotencyKeyRepository", def);
            } catch (Exception ex) {
                throw new IllegalStateException("Failed to register IdempotencyKeyRepository stub", ex);
            }
        }

        private static void registerApprovalRepo(BeanDefinitionRegistry registry) {
            try {
                Class<?> repoClass = Class.forName("com.ledgerguard.approval.AdjustmentApprovalRepository");
                Map<UUID, Object> store = new ConcurrentHashMap<>();

                Object proxy = Proxy.newProxyInstance(
                        repoClass.getClassLoader(),
                        new Class<?>[]{repoClass},
                        (p, method, args) -> {
                            String name = method.getName();
                            if ("save".equals(name)) {
                                Object entity = args[0];
                                UUID id = (UUID) ReflectionTestUtils.getField(entity, "id");
                                if (id == null) {
                                    id = UUID.randomUUID();
                                    ReflectionTestUtils.setField(entity, "id", id);
                                }
                                store.put(id, entity);
                                return entity;
                            }
                            if ("findByIdForUpdate".equals(name)) {
                                return Optional.ofNullable(store.get(args[0]));
                            }
                            if ("existsByProposalId".equals(name)) {
                                UUID targetProposal = (UUID) args[0];
                                return store.values().stream()
                                        .anyMatch(e -> targetProposal.equals(ReflectionTestUtils.getField(e, "proposalId")));
                            }
                            return defaultReturn(method.getReturnType());
                        }
                );

                RootBeanDefinition def = new RootBeanDefinition(repoClass);
                def.setInstanceSupplier(() -> proxy);
                registry.registerBeanDefinition("inMemoryAdjustmentApprovalRepository", def);
            } catch (Exception ex) {
                throw new IllegalStateException("Failed to register AdjustmentApprovalRepository stub", ex);
            }
        }

        private static void registerMockBean(BeanDefinitionRegistry registry, String beanName, String className) {
            try {
                Class<?> targetClass = Class.forName(className);
                RootBeanDefinition def = new RootBeanDefinition(targetClass);
                def.setInstanceSupplier(() -> mock(targetClass));
                registry.registerBeanDefinition(beanName, def);
            } catch (Exception ex) {
                throw new IllegalStateException("Failed to register mock bean " + className, ex);
            }
        }

        private static Object defaultReturn(Class<?> returnType) {
            if (returnType == boolean.class) {
                return false;
            }
            if (returnType == long.class || returnType == int.class) {
                return 0;
            }
            if (Optional.class.equals(returnType)) {
                return Optional.empty();
            }
            if (List.class.equals(returnType)) {
                return List.of();
            }
            return null;
        }

        @Bean
        ObjectMapper objectMapper() {
            return new ObjectMapper()
                    .registerModule(new JavaTimeModule())
                    .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        }

        @Bean
        JwtTokenService jwtTokenService(ObjectMapper objectMapper) {
            return new JwtTokenService(
                    "ledgerguard-test-hmac-sha256-secret-key-at-least-32-bytes",
                    "ledgerguard",
                    objectMapper
            );
        }

        @Bean
        AuditHelper auditHelper() {
            return new AuditHelper();
        }

        @Bean
        LedgerGuardMetrics ledgerGuardMetrics() {
            return new LedgerGuardMetrics(new SimpleMeterRegistry());
        }

        @Bean
        LedgerFacade ledgerFacade() {
            return mock(LedgerFacade.class);
        }

        @Bean
        TriageFacade triageFacade() {
            return mock(TriageFacade.class);
        }

        @Bean
        ReconciliationFacade reconciliationFacade() {
            return mock(ReconciliationFacade.class);
        }

        @Bean
        OutboxPublisher outboxPublisher() {
            return mock(OutboxPublisher.class);
        }

        @Bean
        AuditRecorder auditRecorder() {
            return mock(AuditRecorder.class);
        }

        @Bean
        BreakMemoryRecorder breakMemoryRecorder() {
            return mock(BreakMemoryRecorder.class);
        }
    }
}
