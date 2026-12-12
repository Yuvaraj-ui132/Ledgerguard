package com.ledgerguard.shared;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.support.PropertySourcesPlaceholderConfigurer;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class SecurityHardeningCommit66Test {

    private final WebApplicationContextRunner contextRunner = new WebApplicationContextRunner()
            .withUserConfiguration(SecurityAndDevAuthConfig.class);

    @Test
    void devAuthControllerAndPermitAllAreCompletelyDisabledInCloudProdAndUnsetProfiles() throws Exception {
        for (String[] profiles : new String[][]{
                {"cloud"},
                {"prod"},
                {}
        }) {
            WebApplicationContextRunner runner = profiles.length == 0
                    ? contextRunner
                    : contextRunner.withPropertyValues("spring.profiles.active=" + String.join(",", profiles));

            runner.run(ctx -> {
                assertThat(ctx).doesNotHaveBean(DevAuthController.class);

                MockMvc mvc = MockMvcBuilders.webAppContextSetup(ctx)
                        .apply(springSecurity())
                        .build();

                mvc.perform(post("/api/v1/dev/token")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {"username":"attacker","roles":["ADMIN"],"ttlSeconds":3600}
                                        """))
                        .andExpect(status().isUnauthorized());

                mvc.perform(post("/api/v1/dev/seed-demo"))
                        .andExpect(status().isUnauthorized());
            });
        }
    }

    @Test
    void devAuthControllerIsEnabledInLocalDevTestOnlyWhenOptInFlagIsTrueAndIssuesSeniorCheckerTokens() {
        for (String profile : new String[]{"local", "dev", "test"}) {
            contextRunner.withPropertyValues(
                            "spring.profiles.active=" + profile,
                            "ledgerguard.security.dev-auth-enabled=true"
                    )
                    .run(ctx -> {
                        assertThat(ctx).hasSingleBean(DevAuthController.class);

                        MockMvc mvc = MockMvcBuilders.webAppContextSetup(ctx)
                                .apply(springSecurity())
                                .build();

                        mvc.perform(post("/api/v1/dev/token")
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content("""
                                                {"username":"senior.priya","roles":["SENIOR_CHECKER"],"ttlSeconds":3600}
                                                """))
                                .andExpect(status().isOk())
                                .andExpect(jsonPath("$.token").isNotEmpty())
                                .andExpect(jsonPath("$.roles[0]").value("SENIOR_CHECKER"));
                    });
        }
    }

    @Test
    void renderBlueprintUsesCloudProfileAndV11HardensCurrencyAndAuditTriggers() throws Exception {
        String renderYaml = Files.readString(Path.of("render.yaml"));
        assertThat(renderYaml)
                .contains("key: SPRING_PROFILES_ACTIVE")
                .contains("value: cloud");

        String v11Sql = Files.readString(Path.of("src/main/resources/db/migration/V11__harden_currency_and_audit_invariants.sql"));
        assertThat(v11Sql)
                .doesNotContain("audit_test_bypass")
                .contains("trg_enforce_journal_currency_consistency")
                .contains("DEFERRABLE INITIALLY DEFERRED")
                .contains("BEFORE TRUNCATE ON audit_chain_events")
                .contains("FOR EACH STATEMENT")
                .contains("prevent_audit_chain_mutation()");
    }

    @Configuration
    @EnableWebMvc
    @Import({
            SecurityConfig.class,
            GlobalExceptionHandler.class,
            CorrelationIdFilter.class,
            AuditHelper.class,
            DevAuthController.class
    })
    static class SecurityAndDevAuthConfig {

        @Bean
        static PropertySourcesPlaceholderConfigurer propertySourcesPlaceholderConfigurer() {
            return new PropertySourcesPlaceholderConfigurer();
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
    }
}
