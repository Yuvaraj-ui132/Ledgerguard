package com.ledgerguard.shared;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class CorrelationAndProblemDetailTest {

    private MockMvc mockMvc;
    private LocalValidatorFactoryBean validator;

    @BeforeEach
    void setUp() {
        MDC.clear();
        validator = new LocalValidatorFactoryBean();
        validator.afterPropertiesSet();

        mockMvc = MockMvcBuilders.standaloneSetup(new ProbeController())
                .setControllerAdvice(new GlobalExceptionHandler())
                .addFilters(new CorrelationIdFilter())
                .setValidator(validator)
                .build();
    }

    @AfterEach
    void tearDown() {
        MDC.clear();
        if (validator != null) {
            validator.close();
        }
    }

    @Test
    void generatesUuidCorrelationIdAndClearsMdcWhenHeaderMissing() throws Exception {
        MvcResult result = mockMvc.perform(get("/test/ok"))
                .andExpect(status().isOk())
                .andExpect(header().exists(CorrelationIdFilter.CORRELATION_ID_HEADER))
                .andReturn();

        String headerCorrelationId = result.getResponse().getHeader(CorrelationIdFilter.CORRELATION_ID_HEADER);
        assertThat(headerCorrelationId).isNotBlank();
        assertThat(UUID.fromString(headerCorrelationId)).isNotNull();
        assertThat(result.getResponse().getContentAsString()).contains(headerCorrelationId);
        assertThat(MDC.get(CorrelationIdFilter.MDC_KEY)).isNull();
    }

    @Test
    void echoesValidIncomingCorrelationId() throws Exception {
        mockMvc.perform(get("/test/ok")
                        .header(CorrelationIdFilter.CORRELATION_ID_HEADER, "req-trace-123"))
                .andExpect(status().isOk())
                .andExpect(header().string(CorrelationIdFilter.CORRELATION_ID_HEADER, "req-trace-123"))
                .andExpect(jsonPath("$.mdcCorrelationId").value("req-trace-123"));

        assertThat(MDC.get(CorrelationIdFilter.MDC_KEY)).isNull();
    }

    @Test
    void replacesMalformedAndOversizedCorrelationIdWithFreshUuid() throws Exception {
        String malformedHeader = "bad header\r\nX-Injected: true";
        MvcResult malformedResult = mockMvc.perform(get("/test/ok")
                        .header(CorrelationIdFilter.CORRELATION_ID_HEADER, malformedHeader))
                .andExpect(status().isOk())
                .andReturn();

        String generatedFromMalformed = malformedResult.getResponse()
                .getHeader(CorrelationIdFilter.CORRELATION_ID_HEADER);
        assertThat(generatedFromMalformed)
                .isNotBlank()
                .isNotEqualTo(malformedHeader)
                .doesNotContain(" ")
                .doesNotContain("\r")
                .doesNotContain("X-Injected");
        assertThat(UUID.fromString(generatedFromMalformed)).isNotNull();

        MvcResult oversizedResult = mockMvc.perform(get("/test/ok")
                        .header(CorrelationIdFilter.CORRELATION_ID_HEADER, "a".repeat(65)))
                .andExpect(status().isOk())
                .andReturn();

        String generatedFromOversized = oversizedResult.getResponse()
                .getHeader(CorrelationIdFilter.CORRELATION_ID_HEADER);
        assertThat(generatedFromOversized).hasSize(36);
        assertThat(UUID.fromString(generatedFromOversized)).isNotNull();
    }

    @Test
    void rendersRfc9457ProblemDetailForValidationFailure() throws Exception {
        mockMvc.perform(post("/test/validate")
                        .header(CorrelationIdFilter.CORRELATION_ID_HEADER, "val-trace-400")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "reference": "",
                                  "amountPaise": 0
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(header().string(CorrelationIdFilter.CORRELATION_ID_HEADER, "val-trace-400"))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.title").value("Validation Failed"))
                .andExpect(jsonPath("$.detail").isNotEmpty())
                .andExpect(jsonPath("$.fieldErrors.reference").isNotEmpty())
                .andExpect(jsonPath("$.fieldErrors.amountPaise").isNotEmpty())
                .andExpect(jsonPath("$.correlationId").value("val-trace-400"))
                .andExpect(jsonPath("$.timestamp").isNotEmpty());
    }

    @Test
    void rendersRfc9457ProblemDetailForMalformedJson() throws Exception {
        mockMvc.perform(post("/test/validate")
                        .header(CorrelationIdFilter.CORRELATION_ID_HEADER, "json-trace-400")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{ malformed-json"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(header().string(CorrelationIdFilter.CORRELATION_ID_HEADER, "json-trace-400"))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.title").value("Malformed JSON Request"))
                .andExpect(jsonPath("$.detail").isNotEmpty())
                .andExpect(jsonPath("$.correlationId").value("json-trace-400"))
                .andExpect(jsonPath("$.timestamp").isNotEmpty());
    }

    @Test
    void rendersRfc9457ProblemDetailForIllegalArgumentIllegalStateAndUnexpectedErrors() throws Exception {
        mockMvc.perform(get("/test/illegal-arg")
                        .header(CorrelationIdFilter.CORRELATION_ID_HEADER, "arg-trace-400"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.title").value("Invalid Request Parameter"))
                .andExpect(jsonPath("$.detail").value("page size must be positive"))
                .andExpect(jsonPath("$.correlationId").value("arg-trace-400"))
                .andExpect(jsonPath("$.timestamp").isNotEmpty());

        mockMvc.perform(get("/test/illegal-state")
                        .header(CorrelationIdFilter.CORRELATION_ID_HEADER, "state-trace-409"))
                .andExpect(status().isConflict())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.title").value("State Conflict"))
                .andExpect(jsonPath("$.detail").value("journal already reversed"))
                .andExpect(jsonPath("$.correlationId").value("state-trace-409"))
                .andExpect(jsonPath("$.timestamp").isNotEmpty());

        mockMvc.perform(get("/test/boom")
                        .header(CorrelationIdFilter.CORRELATION_ID_HEADER, "boom-trace-500"))
                .andExpect(status().isInternalServerError())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(500))
                .andExpect(jsonPath("$.title").value("Internal Server Error"))
                .andExpect(jsonPath("$.detail").value("An unexpected internal error occurred."))
                .andExpect(jsonPath("$.correlationId").value("boom-trace-500"))
                .andExpect(jsonPath("$.timestamp").isNotEmpty());
    }

    @Test
    void doesNotSwallowSpringSecurityExceptionsInGenericHandler() {
        GlobalExceptionHandler handler = new GlobalExceptionHandler();
        assertThatThrownBy(() -> handler.handleUnexpected(new AccessDeniedException("denied")))
                .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> handler.handleUnexpected(new BadCredentialsException("bad token")))
                .isInstanceOf(BadCredentialsException.class);
    }

    @RestController
    static class ProbeController {

        @GetMapping("/test/ok")
        Map<String, String> ok() {
            return Map.of("mdcCorrelationId", String.valueOf(MDC.get(CorrelationIdFilter.MDC_KEY)));
        }

        @PostMapping("/test/validate")
        Map<String, Object> validate(@Valid @RequestBody ProbePayload payload) {
            return Map.of("reference", payload.reference(), "amountPaise", payload.amountPaise());
        }

        @GetMapping("/test/illegal-arg")
        void illegalArg() {
            throw new IllegalArgumentException("page size must be positive");
        }

        @GetMapping("/test/illegal-state")
        void illegalState() {
            throw new IllegalStateException("journal already reversed");
        }

        @GetMapping("/test/boom")
        void boom() {
            throw new RuntimeException("jdbc:postgresql://secret-internal-host:5432 failed");
        }
    }

    record ProbePayload(
            @NotBlank(message = "reference is required") String reference,
            @Min(value = 1, message = "amountPaise must be >= 1") long amountPaise
    ) {
    }
}
