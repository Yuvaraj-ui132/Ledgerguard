package com.ledgerguard.shared;

import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Local development endpoint for minting signed HS256 JWTs without an external IdP.
 * Active strictly in {@code local}, {@code dev}, and {@code test} Spring profiles.
 */
@RestController
@RequestMapping("/api/v1/dev")
@Profile({"local", "dev", "test"})
@ConditionalOnProperty(name = "ledgerguard.security.dev-auth-enabled", havingValue = "true")
@RequiredArgsConstructor
class DevAuthController {

    private static final String ROLE_PREFIX = "ROLE_";
    private static final long DEFAULT_TTL_SECONDS = 3600L;
    private static final long MIN_TTL_SECONDS = 60L;
    private static final long MAX_TTL_SECONDS = 86_400L;
    private static final Set<String> ALLOWED_ROLES = Set.of(
            "INGESTION",
            "OPS_MAKER",
            "OPS_CHECKER",
            "SENIOR_CHECKER",
            "AUDITOR",
            "ADMIN"
    );

    private final JwtTokenService jwtTokenService;
    private final AuditHelper auditHelper;

    @PostMapping("/token")
    ResponseEntity<DevJwtMintResponse> mintToken(@Valid @RequestBody DevJwtMintRequest request) {
        String normalizedUsername = request.username().trim();
        List<String> normalizedRoles = normalizeAndValidateRoles(request.roles());

        long requestedTtl = request.ttlSeconds() != null ? request.ttlSeconds() : DEFAULT_TTL_SECONDS;
        long clampedTtl = Math.min(MAX_TTL_SECONDS, Math.max(MIN_TTL_SECONDS, requestedTtl));

        Instant expiresAt = auditHelper.now().plusSeconds(clampedTtl);
        String token = jwtTokenService.issueToken(normalizedUsername, normalizedRoles, clampedTtl);

        return ResponseEntity.ok(new DevJwtMintResponse(
                token,
                "Bearer",
                normalizedUsername,
                normalizedRoles,
                clampedTtl,
                expiresAt
        ));
    }

    private static List<String> normalizeAndValidateRoles(List<String> rawRoles) {
        return rawRoles.stream()
                .map(r -> r.trim().toUpperCase(Locale.ROOT))
                .map(r -> r.startsWith(ROLE_PREFIX) ? r.substring(ROLE_PREFIX.length()) : r)
                .peek(role -> {
                    if (!ALLOWED_ROLES.contains(role)) {
                        throw new IllegalArgumentException(
                                "Unsupported role '" + role + "'. Allowed roles: " + ALLOWED_ROLES);
                    }
                })
                .distinct()
                .toList();
    }
}
