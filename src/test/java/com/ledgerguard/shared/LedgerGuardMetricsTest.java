package com.ledgerguard.shared;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration;
import org.springframework.boot.autoconfigure.orm.jpa.HibernateJpaAutoConfiguration;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(
        classes = LedgerGuardMetricsTest.MetricsTestApp.class,
        properties = {
                "management.endpoints.web.exposure.include=health,info,metrics,prometheus",
                "management.metrics.tags.application=ledgerguard",
                "spring.ai.model.chat=none"
        }
)
@AutoConfigureObservability
@AutoConfigureMockMvc
class LedgerGuardMetricsTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JwtTokenService jwtTokenService;

    @Autowired
    private LedgerGuardMetrics metrics;

    @Test
    void recordsAllDomainCountersAndTagsWithSimpleMeterRegistry() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        LedgerGuardMetrics domainMetrics = new LedgerGuardMetrics(registry);

        domainMetrics.recordJournalPosted("PAYMENT");
        domainMetrics.recordJournalPosted("REVERSAL");
        domainMetrics.recordPaymentCaptured(false);
        domainMetrics.recordPaymentCaptured(false);
        domainMetrics.recordPaymentCaptured(true);
        domainMetrics.recordReconciliationBreak("AMOUNT_MISMATCH_BEYOND_TOLERANCE");
        domainMetrics.recordTriageDecision("PASSED");
        domainMetrics.recordTriageDecision("BLOCKED_BY_GUARDRAIL");
        domainMetrics.recordApprovalDecision("APPROVE");
        domainMetrics.recordApprovalDecision("REJECT");
        domainMetrics.recordOutboxDlqReplay();

        assertThat(registry.get("ledgerguard.ledger.journals.posted").tag("type", "PAYMENT").counter().count()).isEqualTo(1.0);
        assertThat(registry.get("ledgerguard.ledger.journals.posted").tag("type", "REVERSAL").counter().count()).isEqualTo(1.0);
        assertThat(registry.get("ledgerguard.ingestion.payments").tag("outcome", "created").counter().count()).isEqualTo(2.0);
        assertThat(registry.get("ledgerguard.ingestion.payments").tag("outcome", "replayed").counter().count()).isEqualTo(1.0);
        assertThat(registry.get("ledgerguard.reconciliation.breaks").tag("reason", "AMOUNT_MISMATCH_BEYOND_TOLERANCE").counter().count()).isEqualTo(1.0);
        assertThat(registry.get("ledgerguard.triage.decisions").tag("guardrail_status", "PASSED").counter().count()).isEqualTo(1.0);
        assertThat(registry.get("ledgerguard.triage.decisions").tag("guardrail_status", "BLOCKED_BY_GUARDRAIL").counter().count()).isEqualTo(1.0);
        assertThat(registry.get("ledgerguard.approvals.decisions").tag("decision", "APPROVE").counter().count()).isEqualTo(1.0);
        assertThat(registry.get("ledgerguard.approvals.decisions").tag("decision", "REJECT").counter().count()).isEqualTo(1.0);
        assertThat(registry.get("ledgerguard.outbox.dlq.replays").counter().count()).isEqualTo(1.0);

        LedgerGuardMetrics noopMetrics = new LedgerGuardMetrics(null);
        assertThatCode(() -> {
            noopMetrics.recordJournalPosted(null);
            noopMetrics.recordPaymentCaptured(true);
            noopMetrics.recordReconciliationBreak("");
            noopMetrics.recordTriageDecision(null);
            noopMetrics.recordApprovalDecision(null);
            noopMetrics.recordOutboxDlqReplay();
        }).doesNotThrowAnyException();
    }

    @Test
    void securesPrometheusAndMetricsEndpointsWhileKeepingHealthPublic() throws Exception {
        metrics.recordJournalPosted("PAYMENT");
        metrics.recordOutboxDlqReplay();

        mockMvc.perform(get("/actuator/health"))
                .andExpect(status().isOk());

        mockMvc.perform(get("/actuator/prometheus"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(get("/actuator/metrics"))
                .andExpect(status().isUnauthorized());

        String makerToken = jwtTokenService.issueToken("ops.alice", List.of("OPS_MAKER"), 3600L);
        mockMvc.perform(get("/actuator/prometheus")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + makerToken))
                .andExpect(status().isForbidden());

        String auditorToken = jwtTokenService.issueToken("audit.carol", List.of("AUDITOR"), 3600L);
        mockMvc.perform(get("/actuator/prometheus")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + auditorToken))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("ledgerguard_ledger_journals_posted_total")))
                .andExpect(content().string(containsString("ledgerguard_outbox_dlq_replays_total")))
                .andExpect(content().string(containsString("application=\"ledgerguard\"")));

        String adminToken = jwtTokenService.issueToken("admin.dave", List.of("ADMIN"), 3600L);
        mockMvc.perform(get("/actuator/prometheus")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk());
        mockMvc.perform(get("/actuator/metrics")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk());
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration(exclude = {
            DataSourceAutoConfiguration.class,
            HibernateJpaAutoConfiguration.class,
            FlywayAutoConfiguration.class,
            KafkaAutoConfiguration.class
    })
    @Import({LedgerGuardMetrics.class, SecurityConfig.class, GlobalExceptionHandler.class})
    static class MetricsTestApp {

        @Bean
        JwtTokenService jwtTokenService(ObjectMapper objectMapper) {
            return new JwtTokenService(
                    "ledgerguard-test-hmac-sha256-secret-key-at-least-32-bytes",
                    "ledgerguard",
                    objectMapper
            );
        }
    }
}
