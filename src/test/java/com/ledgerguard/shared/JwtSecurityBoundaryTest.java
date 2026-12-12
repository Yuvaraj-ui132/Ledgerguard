package com.ledgerguard.shared;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.junit.jupiter.web.SpringJUnitWebConfig;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringJUnitWebConfig(classes = JwtSecurityBoundaryTest.TestSecurityConfig.class)
class JwtSecurityBoundaryTest {

    @Autowired
    private WebApplicationContext context;

    @Autowired
    private JwtTokenService jwtTokenService;

    @Autowired
    private CorrelationIdFilter correlationIdFilter;

    private MockMvc mockMvc;

    @BeforeEach
    void setUpMockMvc() {
        mockMvc = MockMvcBuilders.webAppContextSetup(context)
                .addFilters(correlationIdFilter)
                .apply(springSecurity())
                .build();
    }

    @Test
    void rejectsExpiredJwtWith401Unauthorized() throws Exception {
        String expiredToken = jwtTokenService.issueToken("ops.alice", List.of("OPS_MAKER"), -60L);

        mockMvc.perform(get("/api/v1/accounts")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + expiredToken)
                        .header(CorrelationIdFilter.CORRELATION_ID_HEADER, "sec-expired-401"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(header().string(CorrelationIdFilter.CORRELATION_ID_HEADER, "sec-expired-401"))
                .andExpect(jsonPath("$.status").value(401))
                .andExpect(jsonPath("$.correlationId").value("sec-expired-401"))
                .andExpect(jsonPath("$.timestamp").isNotEmpty());
    }

    @Test
    void rejectsTamperedSignatureJwtWith401Unauthorized() throws Exception {
        String validToken = jwtTokenService.issueToken("ops.alice", List.of("OPS_MAKER"), 3600L);
        int sigStart = validToken.lastIndexOf('.') + 1;
        char firstSigChar = validToken.charAt(sigStart);
        char replacement = firstSigChar == 'A' ? 'B' : 'A';
        String tamperedToken = validToken.substring(0, sigStart) + replacement + validToken.substring(sigStart + 1);

        mockMvc.perform(get("/api/v1/accounts")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + tamperedToken)
                        .header(CorrelationIdFilter.CORRELATION_ID_HEADER, "sec-tampered-401"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(header().string(CorrelationIdFilter.CORRELATION_ID_HEADER, "sec-tampered-401"))
                .andExpect(jsonPath("$.status").value(401))
                .andExpect(jsonPath("$.correlationId").value("sec-tampered-401"));
    }

    @Test
    void rejectsNoneAlgorithmJwtWith401Unauthorized() throws Exception {
        String validToken = jwtTokenService.issueToken("ops.alice", List.of("ADMIN"), 3600L);
        String[] parts = validToken.split("\\.");
        String noneHeader = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"alg\":\"none\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        String noneAlgToken = noneHeader + "." + parts[1] + "." + parts[2];

        mockMvc.perform(get("/api/v1/accounts")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + noneAlgToken)
                        .header(CorrelationIdFilter.CORRELATION_ID_HEADER, "sec-none-alg-401"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(header().string(CorrelationIdFilter.CORRELATION_ID_HEADER, "sec-none-alg-401"))
                .andExpect(jsonPath("$.status").value(401))
                .andExpect(jsonPath("$.correlationId").value("sec-none-alg-401"));
    }

    @Test
    void rejectsMalformedBearerHeaderWith401Without500() throws Exception {
        mockMvc.perform(get("/api/v1/accounts")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer not-a-jwt")
                        .header(CorrelationIdFilter.CORRELATION_ID_HEADER, "sec-malformed-401"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(header().string(CorrelationIdFilter.CORRELATION_ID_HEADER, "sec-malformed-401"))
                .andExpect(jsonPath("$.status").value(401))
                .andExpect(jsonPath("$.title").value("Authentication Required"))
                .andExpect(jsonPath("$.correlationId").value("sec-malformed-401"));
    }

    @Test
    void rejectsOpsMakerOnAdminOutboxEndpointWith403AndCorrelationId() throws Exception {
        String makerToken = jwtTokenService.issueToken("ops.alice", List.of("OPS_MAKER"), 3600L);

        mockMvc.perform(get("/api/v1/outbox/dead-letters")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + makerToken)
                        .header(CorrelationIdFilter.CORRELATION_ID_HEADER, "sec-forbidden-403"))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(header().string(CorrelationIdFilter.CORRELATION_ID_HEADER, "sec-forbidden-403"))
                .andExpect(jsonPath("$.status").value(403))
                .andExpect(jsonPath("$.title").value("Access Denied"))
                .andExpect(jsonPath("$.correlationId").value("sec-forbidden-403"))
                .andExpect(jsonPath("$.timestamp").isNotEmpty());
    }

    @Configuration
    @EnableWebMvc
    @Import({SecurityConfig.class, GlobalExceptionHandler.class, CorrelationIdFilter.class})
    static class TestSecurityConfig {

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

        @RestController
        static class StubEndpoints {

            @GetMapping({"/api/v1/accounts", "/api/v1/outbox/dead-letters"})
            Map<String, String> stub() {
                return Map.of("status", "ok");
            }
        }
    }
}
