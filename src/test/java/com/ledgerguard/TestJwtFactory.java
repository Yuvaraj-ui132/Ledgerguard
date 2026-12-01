package com.ledgerguard;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ledgerguard.shared.JwtTokenService;

import java.util.List;

/**
 * Test helper for minting signed HMAC-SHA256 Bearer JWTs matching application-test.yml.
 */
final class TestJwtFactory {

    private static final String TEST_SECRET = "ledgerguard-test-hmac-sha256-secret-key-at-least-32-bytes";
    private static final String TEST_ISSUER = "ledgerguard";
    private static final JwtTokenService TOKEN_SERVICE =
            new JwtTokenService(TEST_SECRET, TEST_ISSUER, new ObjectMapper());

    private TestJwtFactory() {
    }

    static String token(String subject, String... roles) {
        return TOKEN_SERVICE.issueToken(subject, List.of(roles), 3600L);
    }

    static String bearer(String subject, String... roles) {
        return "Bearer " + token(subject, roles);
    }

    static String expiredBearer(String subject, String... roles) {
        return "Bearer " + TOKEN_SERVICE.issueToken(subject, List.of(roles), -60L);
    }
}
