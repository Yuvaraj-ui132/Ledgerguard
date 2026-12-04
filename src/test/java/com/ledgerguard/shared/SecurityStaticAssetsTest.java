package com.ledgerguard.shared;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.junit.jupiter.web.SpringJUnitWebConfig;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.util.List;

import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringJUnitWebConfig(classes = SecurityStaticAssetsTest.TestSecurityConfig.class)
class SecurityStaticAssetsTest {

    @Autowired
    private WebApplicationContext context;

    @Autowired
    private JwtTokenService jwtTokenService;

    private MockMvc mockMvc;

    @BeforeEach
    void setUpMockMvc() {
        mockMvc = MockMvcBuilders.webAppContextSetup(context)
                .apply(springSecurity())
                .build();
    }

    @Test
    void permitsUnauthenticatedGetRequestsForStaticConsoleAssets() throws Exception {
        for (String path : List.of("/", "/index.html", "/favicon.ico", "/assets/app.js", "/css/main.css", "/js/console.js")) {
            mockMvc.perform(get(path))
                    .andExpect(status().isOk());
        }

        // Only GET is permitted on static paths; POST falls back to authenticated rule
        mockMvc.perform(post("/index.html"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void rejectsUnauthenticatedApiRequestsWith401AndAllowsAuthorizedJwt() throws Exception {
        mockMvc.perform(get("/api/v1/accounts"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(get("/api/v1/approvals"))
                .andExpect(status().isUnauthorized());

        String makerToken = jwtTokenService.issueToken("ops.alice", List.of("OPS_MAKER"), 3600L);
        mockMvc.perform(get("/api/v1/accounts")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + makerToken))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/approvals")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + makerToken))
                .andExpect(status().isOk());
    }

    @Configuration
    @EnableWebMvc
    @Import({SecurityConfig.class, GlobalExceptionHandler.class})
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

            @GetMapping({
                    "/",
                    "/index.html",
                    "/favicon.ico",
                    "/assets/app.js",
                    "/css/main.css",
                    "/js/console.js"
            })
            String staticResource() {
                return "ok";
            }

            @GetMapping({"/api/v1/accounts", "/api/v1/approvals"})
            String protectedApi() {
                return "ok";
            }
        }
    }
}
