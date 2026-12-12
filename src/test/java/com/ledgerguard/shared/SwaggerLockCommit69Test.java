package com.ledgerguard.shared;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration;
import org.springframework.boot.autoconfigure.orm.jpa.HibernateJpaAutoConfiguration;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(
        classes = SwaggerLockCommit69Test.DisabledSwaggerApp.class,
        properties = {
                "springdoc.api-docs.enabled=false",
                "springdoc.swagger-ui.enabled=false",
                "spring.ai.model.chat=none"
        }
)
@AutoConfigureMockMvc
class SwaggerLockCommit69Test {

    @Autowired
    private MockMvc mockMvc;

    @Test
    void openApiAndSwaggerUiReturn404WhenDisabledInProductionAndCloudProfiles() throws Exception {
        mockMvc.perform(get("/v3/api-docs"))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/swagger-ui.html"))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/swagger-ui/index.html"))
                .andExpect(status().isNotFound());

        String baseYml = Files.readString(Path.of("src/main/resources/application.yml")).replace("\r\n", "\n");
        assertThat(baseYml)
                .contains("api-docs:\n    enabled: false")
                .contains("swagger-ui:\n    enabled: false");

        String cloudYml = Files.readString(Path.of("src/main/resources/application-cloud.yml")).replace("\r\n", "\n");
        String prodYml = Files.readString(Path.of("src/main/resources/application-prod.yml")).replace("\r\n", "\n");
        assertThat(cloudYml).doesNotContain("swagger-ui:\n    enabled: true").doesNotContain("api-docs:\n    enabled: true");
        assertThat(prodYml).doesNotContain("swagger-ui:\n    enabled: true").doesNotContain("api-docs:\n    enabled: true");

        for (String devConfig : new String[]{
                "src/main/resources/application-local.yml",
                "src/main/resources/application-dev.yml",
                "src/test/resources/application-test.yml"
        }) {
            String yml = Files.readString(Path.of(devConfig)).replace("\r\n", "\n");
            assertThat(yml)
                    .contains("api-docs:\n    enabled: true")
                    .contains("swagger-ui:\n    enabled: true");
        }
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration(exclude = {
            DataSourceAutoConfiguration.class,
            HibernateJpaAutoConfiguration.class,
            FlywayAutoConfiguration.class,
            KafkaAutoConfiguration.class
    })
    @Import({OpenApiConfig.class, SecurityConfig.class, GlobalExceptionHandler.class})
    static class DisabledSwaggerApp {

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
