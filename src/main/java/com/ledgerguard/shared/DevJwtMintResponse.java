package com.ledgerguard.shared;

import java.time.Instant;
import java.util.List;

/**
 * Response payload containing a minted JWT token and metadata for local development.
 */
public record DevJwtMintResponse(
        String token,
        String tokenType,
        String username,
        List<String> roles,
        long expiresInSeconds,
        Instant expiresAt
) {
}
