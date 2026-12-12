package com.ledgerguard.shared;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Stateless HMAC-SHA256 JWT issuer and verifier requiring no external IdP.
 */
@Component
public class JwtTokenService {

    private static final String HMAC_ALG = "HmacSHA256";
    private static final Base64.Encoder BASE64_URL_ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder BASE64_URL_DECODER = Base64.getUrlDecoder();
    private static final Set<String> KNOWN_PLACEHOLDER_SECRETS = Set.of(
            "ledgerguard-dev-hmac-sha256-secret-key-min-32-bytes",
            "ledgerguard-local-jwt-hmac-sha256-secret-key-min-32-bytes",
            "ledgerguard-test-hmac-sha256-secret-key-at-least-32-bytes",
            "ledgerguard-dev-audit-hmac-sha256-secret-key-min-32-bytes",
            "ledgerguard-local-audit-hmac-sha256-secret-key-min-32-bytes",
            "ledgerguard-test-audit-hmac-sha256-secret-key-at-least-32-bytes",
            "replace-with-at-least-32-char-base64-or-hex-secret",
            "changeme",
            "secret",
            "dev-secret",
            "default-secret"
    );

    private final byte[] secretBytes;
    private final String expectedIssuer;
    private final ObjectMapper objectMapper;
    private final Clock clock = Clock.systemUTC();

    public JwtTokenService(
            String jwtSecret,
            String expectedIssuer,
            ObjectMapper objectMapper) {
        this(jwtSecret, expectedIssuer, objectMapper, null);
    }

    @Autowired
    public JwtTokenService(
            @Value("${ledgerguard.security.jwt-secret:}") String jwtSecret,
            @Value("${ledgerguard.security.jwt-issuer:ledgerguard}") String expectedIssuer,
            ObjectMapper objectMapper,
            @Autowired(required = false) Environment environment) {
        validateJwtSecret(jwtSecret, environment);
        this.secretBytes = jwtSecret.getBytes(StandardCharsets.UTF_8);
        this.expectedIssuer = expectedIssuer;
        this.objectMapper = objectMapper;
    }

    private static void validateJwtSecret(String jwtSecret, Environment environment) {
        boolean strictProfile = environment != null
                && !environment.acceptsProfiles(Profiles.of("local | dev | test"));
        String trimmed = jwtSecret == null ? "" : jwtSecret.trim();
        if (strictProfile) {
            if (trimmed.isEmpty() || trimmed.getBytes(StandardCharsets.UTF_8).length < 32) {
                throw new IllegalStateException(
                        "Fail-closed security error: ledgerguard.security.jwt-secret must be at least 32 bytes when local/dev/test profile is not active");
            }
            if (KNOWN_PLACEHOLDER_SECRETS.contains(trimmed.toLowerCase(Locale.ROOT))) {
                throw new IllegalStateException(
                        "Fail-closed security error: ledgerguard.security.jwt-secret must not use a dev/placeholder secret when local/dev/test profile is not active");
            }
        }
        if (jwtSecret == null || jwtSecret.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new IllegalArgumentException("ledgerguard.security.jwt-secret must be at least 32 bytes for HS256");
        }
    }

    /**
     * Issues a signed HS256 JWT for the given subject and roles.
     */
    public String issueToken(String subject, List<String> roles, long ttlSeconds) {
        if (subject == null || subject.isBlank()) {
            throw new IllegalArgumentException("JWT subject must not be blank");
        }
        Instant now = Instant.now(clock);
        Instant exp = now.plusSeconds(ttlSeconds);

        Map<String, Object> header = Map.of("alg", "HS256", "typ", "JWT");
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("sub", subject.trim());
        claims.put("roles", normalizeRoles(roles));
        claims.put("iss", expectedIssuer);
        claims.put("iat", now.getEpochSecond());
        claims.put("exp", exp.getEpochSecond());

        try {
            String headerSegment = BASE64_URL_ENCODER.encodeToString(objectMapper.writeValueAsBytes(header));
            String payloadSegment = BASE64_URL_ENCODER.encodeToString(objectMapper.writeValueAsBytes(claims));
            String signingInput = headerSegment + "." + payloadSegment;
            String signatureSegment = BASE64_URL_ENCODER.encodeToString(sign(signingInput));
            return signingInput + "." + signatureSegment;
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to sign JWT", ex);
        }
    }

    /**
     * Verifies signature, issuer, and expiry of an HS256 token and returns extracted principal claims.
     */
    public Optional<JwtPrincipal> parseAndVerify(String token) {
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        String[] parts = token.split("\\.");
        if (parts.length != 3) {
            return Optional.empty();
        }

        try {
            byte[] headerBytes = BASE64_URL_DECODER.decode(parts[0]);
            Map<String, Object> header = objectMapper.readValue(headerBytes, new TypeReference<>() {});
            if (!"HS256".equals(header.get("alg"))) {
                return Optional.empty();
            }

            String signingInput = parts[0] + "." + parts[1];
            byte[] expectedSig = sign(signingInput);
            byte[] providedSig = BASE64_URL_DECODER.decode(parts[2]);
            if (!MessageDigest.isEqual(expectedSig, providedSig)) {
                return Optional.empty();
            }

            byte[] payloadBytes = BASE64_URL_DECODER.decode(parts[1]);
            Map<String, Object> claims = objectMapper.readValue(payloadBytes, new TypeReference<>() {});

            Object subObj = claims.get("sub");
            if (!(subObj instanceof String sub) || sub.isBlank()) {
                return Optional.empty();
            }

            Object issObj = claims.get("iss");
            if (issObj != null && !expectedIssuer.equals(issObj.toString())) {
                return Optional.empty();
            }

            Object expObj = claims.get("exp");
            if (!(expObj instanceof Number expNum)) {
                return Optional.empty();
            }
            Instant expiresAt = Instant.ofEpochSecond(expNum.longValue());
            if (!Instant.now(clock).isBefore(expiresAt)) {
                return Optional.empty();
            }

            List<String> roles = extractRoles(claims.get("roles"));
            return Optional.of(new JwtPrincipal(sub.trim(), roles));
        } catch (Exception ex) {
            return Optional.empty();
        }
    }

    private byte[] sign(String signingInput) throws GeneralSecurityException {
        Mac mac = Mac.getInstance(HMAC_ALG);
        mac.init(new SecretKeySpec(secretBytes, HMAC_ALG));
        return mac.doFinal(signingInput.getBytes(StandardCharsets.UTF_8));
    }

    private List<String> extractRoles(Object rolesClaim) {
        if (rolesClaim instanceof Collection<?> collection) {
            return normalizeRoles(collection.stream().map(Object::toString).toList());
        }
        if (rolesClaim instanceof String single) {
            return normalizeRoles(List.of(single));
        }
        return List.of();
    }

    private List<String> normalizeRoles(List<String> rawRoles) {
        if (rawRoles == null) {
            return List.of();
        }
        return rawRoles.stream()
                .filter(r -> r != null && !r.isBlank())
                .map(String::trim)
                .map(r -> r.startsWith("ROLE_") ? r : "ROLE_" + r)
                .distinct()
                .toList();
    }

    public record JwtPrincipal(String subject, List<String> roles) {
    }
}
