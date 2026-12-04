package com.ledgerguard.shared;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class DevJwtDtoValidationTest {

    private static ValidatorFactory validatorFactory;
    private static Validator validator;

    @BeforeAll
    static void setUpValidator() {
        validatorFactory = Validation.buildDefaultValidatorFactory();
        validator = validatorFactory.getValidator();
    }

    @AfterAll
    static void closeValidatorFactory() {
        if (validatorFactory != null) {
            validatorFactory.close();
        }
    }

    @Test
    void acceptsValidUsernameAndRolesWithNullableOrPositiveTtl() {
        DevJwtMintRequest requestWithDefaultTtl = new DevJwtMintRequest(
                "ops.alice",
                List.of("OPS_MAKER"),
                null
        );
        DevJwtMintRequest requestWithCustomTtl = new DevJwtMintRequest(
                "sec.admin",
                List.of("ADMIN", "AUDITOR"),
                3600L
        );

        assertThat(validator.validate(requestWithDefaultTtl)).isEmpty();
        assertThat(validator.validate(requestWithCustomTtl)).isEmpty();

        Instant expiresAt = Instant.now().plusSeconds(3600L);
        DevJwtMintResponse response = new DevJwtMintResponse(
                "jwt-token",
                "Bearer",
                "ops.alice",
                List.of("OPS_MAKER"),
                3600L,
                expiresAt
        );
        assertThat(response.tokenType()).isEqualTo("Bearer");
        assertThat(response.expiresInSeconds()).isEqualTo(3600L);
        assertThat(response.expiresAt()).isEqualTo(expiresAt);
    }

    @Test
    void rejectsBlankUsername() {
        Set<ConstraintViolation<DevJwtMintRequest>> blankViolations = validator.validate(
                new DevJwtMintRequest("   ", List.of("OPS_MAKER"), null)
        );
        Set<ConstraintViolation<DevJwtMintRequest>> nullViolations = validator.validate(
                new DevJwtMintRequest(null, List.of("OPS_MAKER"), 3600L)
        );

        assertThat(blankViolations)
                .extracting(v -> v.getPropertyPath().toString())
                .containsExactly("username");
        assertThat(nullViolations)
                .extracting(v -> v.getPropertyPath().toString())
                .containsExactly("username");
    }

    @Test
    void rejectsEmptyRolesOrBlankRoleElement() {
        Set<ConstraintViolation<DevJwtMintRequest>> emptyRoles = validator.validate(
                new DevJwtMintRequest("ops.alice", List.of(), null)
        );
        Set<ConstraintViolation<DevJwtMintRequest>> blankRoleElement = validator.validate(
                new DevJwtMintRequest("ops.alice", List.of("   "), null)
        );

        assertThat(emptyRoles)
                .extracting(v -> v.getPropertyPath().toString())
                .containsExactly("roles");
        assertThat(blankRoleElement).isNotEmpty();
    }
}
