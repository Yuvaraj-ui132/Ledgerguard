package com.ledgerguard.audit;

import tools.jackson.databind.ObjectMapper;
import com.ledgerguard.shared.AuditHelper;
import com.ledgerguard.shared.JwtTokenService;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class SecurityHardeningCommit68Test {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void unsetProfileFailsClosedWhenJwtOrAuditSecretIsMissingWeakPlaceholderOrIdentical() throws Exception {
        String baseYml = Files.readString(Path.of("src/main/resources/application.yml"));
        assertThat(baseYml)
                .contains("jwt-secret: ${LEDGERGUARD_JWT_SECRET:}")
                .contains("audit-hmac-secret: ${AUDIT_HMAC_SECRET:${LEDGERGUARD_AUDIT_HMAC_SECRET:}}")
                .doesNotContain("ledgerguard-dev-hmac-sha256-secret-key-min-32-bytes");

        String localYml = Files.readString(Path.of("src/main/resources/application-local.yml"));
        String devYml = Files.readString(Path.of("src/main/resources/application-dev.yml"));
        String testYml = Files.readString(Path.of("src/test/resources/application-test.yml"));
        assertThat(localYml).contains("jwt-secret:").contains("audit-hmac-secret:").contains("dev-auth-enabled:");
        assertThat(devYml).contains("jwt-secret:").contains("audit-hmac-secret:").contains("dev-auth-enabled:");
        assertThat(testYml).contains("jwt-secret:").contains("audit-hmac-secret:").contains("dev-auth-enabled: true");

        String dockerfile = Files.readString(Path.of("Dockerfile"));
        String renderYaml = Files.readString(Path.of("render.yaml"));
        assertThat(dockerfile).contains("ENV SPRING_PROFILES_ACTIVE=cloud");
        assertThat(renderYaml).contains("key: AUDIT_HMAC_SECRET").contains("generateValue: true");

        // No profile set -> strict mode!
        MockEnvironment unsetProfileEnv = new MockEnvironment();

        assertThatThrownBy(() -> new JwtTokenService("", "ledgerguard", objectMapper, unsetProfileEnv))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Fail-closed security error");

        assertThatThrownBy(() -> new JwtTokenService("short", "ledgerguard", objectMapper, unsetProfileEnv))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Fail-closed security error");

        assertThatThrownBy(() -> new JwtTokenService(
                "ledgerguard-dev-hmac-sha256-secret-key-min-32-bytes",
                "ledgerguard",
                objectMapper,
                unsetProfileEnv))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Fail-closed security error");

        String strongJwtSecret = "prod-distinct-jwt-secret-key-0123456789abcdef";
        AuditChainEventRepository repo = mock(AuditChainEventRepository.class);
        TrialBalanceProvider tb = mock(TrialBalanceProvider.class);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        AuditHelper helper = new AuditHelper();

        // Missing / short / placeholder / identical audit secret must fail closed
        assertThatThrownBy(() -> new AuditChainService(
                repo, tb, jdbc, objectMapper, helper, "", strongJwtSecret, unsetProfileEnv))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Fail-closed security error");

        assertThatThrownBy(() -> new AuditChainService(
                repo, tb, jdbc, objectMapper, helper, "too-short", strongJwtSecret, unsetProfileEnv))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Fail-closed security error");

        assertThatThrownBy(() -> new AuditChainService(
                repo, tb, jdbc, objectMapper, helper,
                "ledgerguard-local-audit-hmac-sha256-secret-key-min-32-bytes",
                strongJwtSecret, unsetProfileEnv))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Fail-closed security error");

        assertThatThrownBy(() -> new AuditChainService(
                repo, tb, jdbc, objectMapper, helper,
                "replace-with-distinct-at-least-32-char-audit-hmac-secret",
                strongJwtSecret, unsetProfileEnv))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Fail-closed security error");

        assertThatThrownBy(() -> new AuditChainService(
                repo, tb, jdbc, objectMapper, helper, strongJwtSecret, strongJwtSecret, unsetProfileEnv))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("distinct");

        // Distinct strong audit secret passes cleanly
        AuditChainService validService = new AuditChainService(
                repo, tb, jdbc, objectMapper, helper,
                "prod-distinct-audit-hmac-secret-9876543210fedcba",
                strongJwtSecret,
                unsetProfileEnv
        );
        assertThat(validService).isNotNull();
    }
}
