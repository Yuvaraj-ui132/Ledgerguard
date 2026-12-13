package com.ledgerguard.shared;

import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ApiRateLimitAndConsoleSecurityTest {

    private final WebApplicationContextRunner contextRunner = new WebApplicationContextRunner()
            .withUserConfiguration(RateLimitSecurityConfig.class);

    @Test
    void rateLimiterReturns429WithProblemDetailWhenThresholdExceededAndIsolatesPrincipalsAndStaticAssets() {
        contextRunner.withPropertyValues("ledgerguard.security.api-rate-limit-per-minute=3")
                .run(ctx -> {
                    JwtTokenService jwt = ctx.getBean(JwtTokenService.class);
                    CorrelationIdFilter correlationFilter = ctx.getBean(CorrelationIdFilter.class);
                    MockMvc mvc = MockMvcBuilders.webAppContextSetup(ctx)
                            .addFilters(correlationFilter)
                            .apply(springSecurity())
                            .build();

                    String aliceToken = jwt.issueToken("ops.alice", List.of("OPS_MAKER"), 3600L);
                    String bobToken = jwt.issueToken("lead.bob", List.of("OPS_CHECKER"), 3600L);

                    for (int remaining : new int[]{2, 1, 0}) {
                        mvc.perform(get("/api/v1/accounts")
                                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                                .andExpect(status().isOk())
                                .andExpect(header().string("X-RateLimit-Limit", "3"))
                                .andExpect(header().string("X-RateLimit-Remaining", String.valueOf(remaining)));
                    }

                    // 4th request from ops.alice -> 429 Too Many Requests
                    mvc.perform(get("/api/v1/accounts")
                                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken)
                                    .header(CorrelationIdFilter.CORRELATION_ID_HEADER, "rl-trace-429"))
                            .andExpect(status().isTooManyRequests())
                            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                            .andExpect(header().exists("Retry-After"))
                            .andExpect(header().string("X-RateLimit-Remaining", "0"))
                            .andExpect(jsonPath("$.status").value(429))
                            .andExpect(jsonPath("$.title").value("Too Many Requests"))
                            .andExpect(jsonPath("$.correlationId").value("rl-trace-429"));

                    // Independent principal lead.bob is unaffected
                    mvc.perform(get("/api/v1/accounts")
                                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + bobToken))
                            .andExpect(status().isOk());

                    // Static console assets remain outside API rate limit
                    mvc.perform(get("/index.html")).andExpect(status().isOk());
                    mvc.perform(get("/css/console.css")).andExpect(status().isOk());
                });
    }

    @Test
    void rateLimitBucketRefillsCleanlyAfterWindowAdvances() throws Exception {
        AtomicLong epochMillis = new AtomicLong(1_700_000_000_000L);
        Clock mutableClock = new Clock() {
            @Override
            public ZoneOffset getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(java.time.ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return Instant.ofEpochMilli(epochMillis.get());
            }
        };

        ApiRateLimitFilter filter = new ApiRateLimitFilter(1, new ObjectMapper(), mutableClock);

        MockHttpServletRequest req1 = new MockHttpServletRequest("GET", "/api/v1/accounts");
        req1.setRemoteAddr("198.51.100.10");
        MockHttpServletResponse res1 = new MockHttpServletResponse();
        filter.doFilter(req1, res1, new MockFilterChain());
        assertThat(res1.getStatus()).isEqualTo(200);

        MockHttpServletRequest req2 = new MockHttpServletRequest("GET", "/api/v1/accounts");
        req2.setRemoteAddr("198.51.100.10");
        MockHttpServletResponse res2 = new MockHttpServletResponse();
        filter.doFilter(req2, res2, new MockFilterChain());
        assertThat(res2.getStatus()).isEqualTo(429);

        epochMillis.addAndGet(60_000L);
        MockHttpServletRequest req3 = new MockHttpServletRequest("GET", "/api/v1/accounts");
        req3.setRemoteAddr("198.51.100.10");
        MockHttpServletResponse res3 = new MockHttpServletResponse();
        filter.doFilter(req3, res3, new MockFilterChain());
        assertThat(res3.getStatus()).isEqualTo(200);
    }

    @Test
    void opsConsoleIndexHtmlHasNoExternalCdnScriptsAndBindsSelfHostedCss() throws Exception {
        String indexHtml = Files.readString(Path.of("src/main/resources/static/index.html"));
        String consoleCss = Files.readString(Path.of("src/main/resources/static/css/console.css"));

        assertThat(indexHtml)
                .doesNotContain("cdn.tailwindcss.com")
                .doesNotContain("<script src=\"http://")
                .doesNotContain("<script src=\"https://")
                .contains("href=\"/css/console.css\"")
                .contains("src=\"/js/console.js\"");

        assertThat(consoleCss)
                .contains(".hidden { display: none; }")
                .contains(".bg-slate-950");

        String consoleJs = Files.readString(Path.of("src/main/resources/static/js/console.js"));
        assertThat(indexHtml)
                .contains("data-roles=\"INGESTION\"")
                .contains("Post incoming payments &amp; read ledger");
        assertThat(consoleJs)
                .doesNotContain("or INGESTION role")
                .contains("hasJournalReversalPrivilege()")
                .contains("roles.includes('OPS_CHECKER') || roles.includes('SENIOR_CHECKER') || roles.includes('ADMIN')");
    }

    @Test
    void dockerComposeBindsAllExposedPortsStrictlyToLocalhost() throws Exception {
        String composeYaml = Files.readString(Path.of("docker-compose.yml"));
        assertThat(composeYaml)
                .contains("127.0.0.1:${POSTGRES_PORT:-5432}:5432")
                .contains("127.0.0.1:29092:29092")
                .contains("127.0.0.1:${PORT:-8080}:${PORT:-8080}");
    }

    @Configuration
    @EnableWebMvc
    @Import({SecurityConfig.class, GlobalExceptionHandler.class, CorrelationIdFilter.class})
    static class RateLimitSecurityConfig {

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
        RateLimitDummyController dummyController() {
            return new RateLimitDummyController();
        }
    }

    @RestController
    static class RateLimitDummyController {
        @GetMapping("/api/v1/accounts")
        String accounts() {
            return "ok";
        }

        @GetMapping({"/index.html", "/css/console.css"})
        String assets() {
            return "ok";
        }
    }
}
