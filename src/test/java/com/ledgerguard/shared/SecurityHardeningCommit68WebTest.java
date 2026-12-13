package com.ledgerguard.shared;

import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.support.PropertySourcesPlaceholderConfigurer;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class SecurityHardeningCommit68WebTest {

    private static final Pattern INLINE_EVENT_HANDLER_PATTERN = Pattern.compile("(?i)\\bon[a-z]+\\s*=");

    @Test
    void consoleHtmlAndJsContainZeroInlineEventHandlersAndSecurityConfigEmitsStrictCsp() throws Exception {
        String indexHtml = Files.readString(Path.of("src/main/resources/static/index.html"));
        String consoleJs = Files.readString(Path.of("src/main/resources/static/js/console.js"));

        assertThat(INLINE_EVENT_HANDLER_PATTERN.matcher(indexHtml).find()).isFalse();
        assertThat(INLINE_EVENT_HANDLER_PATTERN.matcher(consoleJs).find()).isFalse();
        assertThat(consoleJs).contains("case 'reject-reversal':");

        String demoRunbook = Files.readString(Path.of("docs/DEMO_RUNBOOK.md"));
        assertThat(demoRunbook)
                .contains("POST_UNMATCHED_SETTLEMENT_CREDIT")
                .doesNotContain("BOOK_TO_SUSPENSE");

        // Verify all GitHub Actions uses: statements are pinned to 40-char commit SHAs
        List<String> ciUsesLines = Files.readAllLines(Path.of(".github/workflows/ci.yml")).stream()
                .map(String::trim)
                .filter(line -> line.startsWith("uses:") || line.startsWith("- uses:"))
                .toList();
        assertThat(ciUsesLines).hasSizeGreaterThanOrEqualTo(7);
        for (String line : ciUsesLines) {
            assertThat(line)
                    .as("Expected 40-char SHA pin in CI workflow line: %s", line)
                    .matches("(?:-\\s+)?uses:\\s+[^@\\s]+@[0-9a-f]{40}(\\s+#.*)?");
        }

        new WebApplicationContextRunner()
                .withUserConfiguration(CspAndDevAuthTestConfig.class)
                .withPropertyValues("spring.profiles.active=local")
                .run(ctx -> {
                    MockMvc mvc = MockMvcBuilders.webAppContextSetup(ctx)
                            .apply(springSecurity())
                            .build();

                    mvc.perform(get("/index.html"))
                            .andExpect(status().isOk())
                            .andExpect(header().string(
                                    "Content-Security-Policy",
                                    "default-src 'self'; script-src 'self'; style-src 'self'; "
                                            + "img-src 'self' data:; connect-src 'self'; "
                                            + "object-src 'none'; base-uri 'self'; frame-ancestors 'none'"
                            ));
                });
    }

    @Test
    void devAuthControllerRemainsDisabledInLocalProfileUnlessExplicitlyEnabled() {
        for (String[] props : new String[][]{
                {"spring.profiles.active=local"},
                {"spring.profiles.active=local", "ledgerguard.security.dev-auth-enabled=false"},
                {"spring.profiles.active=dev", "ledgerguard.security.dev-auth-enabled=false"}
        }) {
            new WebApplicationContextRunner()
                    .withUserConfiguration(CspAndDevAuthTestConfig.class)
                    .withPropertyValues(props)
                    .run(ctx -> {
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
                    });
        }
    }

    @Configuration
    @EnableWebMvc
    @Import({SecurityConfig.class, GlobalExceptionHandler.class, CorrelationIdFilter.class, AuditHelper.class, DevAuthController.class})
    static class CspAndDevAuthTestConfig {

        @Bean
        static PropertySourcesPlaceholderConfigurer propertySourcesPlaceholderConfigurer() {
            return new PropertySourcesPlaceholderConfigurer();
        }

        @Bean
        ObjectMapper objectMapper() {
            return new ObjectMapper();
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
        DummyAssetController dummyAssetController() {
            return new DummyAssetController();
        }
    }

    @RestController
    static class DummyAssetController {
        @GetMapping("/index.html")
        String indexHtml() {
            return "ok";
        }
    }
}
