package com.ledgerguard.shared;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * OpenAPI 3 specification and JWT Bearer security definition for LedgerGuard REST APIs.
 */
@Configuration
public class OpenApiConfig {

    public static final String BEARER_AUTH_SCHEME = "bearerAuth";

    @Bean
    public OpenAPI ledgerGuardOpenApi() {
        return new OpenAPI()
                .info(new Info()
                        .title("LedgerGuard Autonomous Financial Ledger & Reconciliation API")
                        .version("v1")
                        .description("Double-entry ledger, idempotent payment ingestion, transactional outbox, "
                                + "3-pass reconciliation, guardrailed pgvector AI triage, Four-Eyes Maker-Checker "
                                + "approvals, and SHA-256 tamper-evident audit API."))
                .addSecurityItem(new SecurityRequirement().addList(BEARER_AUTH_SCHEME))
                .components(new Components()
                        .addSecuritySchemes(
                                BEARER_AUTH_SCHEME,
                                new SecurityScheme()
                                        .name(BEARER_AUTH_SCHEME)
                                        .type(SecurityScheme.Type.HTTP)
                                        .scheme("bearer")
                                        .bearerFormat("JWT")
                        ));
    }
}
