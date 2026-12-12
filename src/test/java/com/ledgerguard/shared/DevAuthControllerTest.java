package com.ledgerguard.shared;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class DevAuthControllerTest {

    private static final String TEST_SECRET = "ledgerguard-test-hmac-sha256-secret-key-at-least-32-bytes";

    private ObjectMapper objectMapper;
    private JwtTokenService jwtTokenService;
    private JwtAuthenticationFilter jwtAuthenticationFilter;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        jwtTokenService = new JwtTokenService(TEST_SECRET, "ledgerguard", objectMapper);
        jwtAuthenticationFilter = new JwtAuthenticationFilter(jwtTokenService);
        DevAuthController controller = new DevAuthController(jwtTokenService, new AuditHelper());
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void mintsJwtAcceptedByJwtTokenServiceAndJwtAuthenticationFilter() throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/dev/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "username": "ops.alice",
                                  "roles": ["OPS_MAKER"]
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tokenType").value("Bearer"))
                .andExpect(jsonPath("$.username").value("ops.alice"))
                .andExpect(jsonPath("$.roles[0]").value("OPS_MAKER"))
                .andExpect(jsonPath("$.expiresInSeconds").value(3600))
                .andReturn();

        DevJwtMintResponse response = objectMapper.readValue(
                result.getResponse().getContentAsString(),
                DevJwtMintResponse.class
        );
        assertThat(response.token()).isNotBlank();
        assertThat(response.expiresAt()).isNotNull();

        var parsed = jwtTokenService.parseAndVerify(response.token()).orElseThrow();
        assertThat(parsed.subject()).isEqualTo("ops.alice");
        assertThat(parsed.roles()).containsExactly("ROLE_OPS_MAKER");

        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/accounts");
        request.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + response.token());
        jwtAuthenticationFilter.doFilter(request, new MockHttpServletResponse(), mock(FilterChain.class));

        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        assertThat(authentication).isNotNull();
        assertThat(authentication.getName()).isEqualTo("ops.alice");
        assertThat(authentication.getAuthorities())
                .extracting(GrantedAuthority::getAuthority)
                .containsExactly("ROLE_OPS_MAKER");
    }

    @Test
    void normalizesRolePrefixAndClampsTtlBounds() throws Exception {
        mockMvc.perform(post("/api/v1/dev/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "username": "admin.raj",
                                  "roles": ["ROLE_admin", "ADMIN"],
                                  "ttlSeconds": 5
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.roles.length()").value(1))
                .andExpect(jsonPath("$.roles[0]").value("ADMIN"))
                .andExpect(jsonPath("$.expiresInSeconds").value(60));

        mockMvc.perform(post("/api/v1/dev/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "username": "auditor.nia",
                                  "roles": ["AUDITOR"],
                                  "ttlSeconds": 999999
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.expiresInSeconds").value(86400));
    }

    @Test
    void rejectsUnknownRolesWith400AndIsProfileGatedFromProd() throws Exception {
        Profile profileAnnotation = DevAuthController.class.getAnnotation(Profile.class);
        assertThat(profileAnnotation).isNotNull();
        assertThat(List.of(profileAnnotation.value())).containsExactlyInAnyOrder("local", "dev", "test");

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

        mockMvc.perform(post("/api/v1/dev/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "username": "attacker",
                                  "roles": ["ROLE_SUPER_HACKER"]
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));
    }
}
