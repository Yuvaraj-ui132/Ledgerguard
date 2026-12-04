package com.ledgerguard.shared;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;

import java.util.List;

/**
 * Request payload for minting a local development HS256 JWT token.
 */
public record DevJwtMintRequest(
        @NotBlank String username,
        @NotEmpty List<@NotBlank String> roles,
        Long ttlSeconds
) {
}
