package com.ledgerguard.triage;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Deterministic 64-dimensional L2-normalized embedding generator for reconciliation break patterns.
 * Uses PII redaction, token/bigram normalization, and signed SHA-256 feature hashing so vector
 * retrieval runs identically across offline tests and production without external embedding APIs.
 */
@Component
@RequiredArgsConstructor
class BreakEmbeddingService {

    static final int DIMENSIONS = 64;

    private final PiiRedactor piiRedactor;

    String normalizePattern(String provider, String breakReason, String rawNarration) {
        String safeProvider = normalizeField(provider, "unknown");
        String safeReason = normalizeField(breakReason, "unknown");
        List<String> tokens = tokenizeNarration(rawNarration);
        return "provider=" + safeProvider
                + " reason=" + safeReason
                + " tokens=" + String.join(" ", tokens);
    }

    float[] embed(String provider, String breakReason, String rawNarration) {
        float[] vector = new float[DIMENSIONS];

        String safeProvider = normalizeField(provider, "unknown");
        String safeReason = normalizeField(breakReason, "unknown");
        projectFeature(vector, "provider:" + safeProvider, 2.0f);
        projectFeature(vector, "reason:" + safeReason, 2.0f);

        List<String> tokens = tokenizeNarration(rawNarration);
        for (int i = 0; i < tokens.size(); i++) {
            String token = tokens.get(i);
            projectFeature(vector, "tok:" + token, 1.0f);
            if (i + 1 < tokens.size()) {
                projectFeature(vector, "bg:" + token + "_" + tokens.get(i + 1), 0.75f);
            }
        }

        return l2Normalize(vector);
    }

    String toVectorLiteral(float[] vector) {
        if (vector == null || vector.length != DIMENSIONS) {
            throw new IllegalArgumentException("Embedding vector must have exactly " + DIMENSIONS + " dimensions");
        }
        StringBuilder sb = new StringBuilder(DIMENSIONS * 10);
        sb.append('[');
        for (int i = 0; i < vector.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            float val = Float.isFinite(vector[i]) ? (vector[i] == 0.0f ? 0.0f : vector[i]) : 0.0f;
            sb.append(String.format(Locale.ROOT, "%.6f", val));
        }
        sb.append(']');
        return sb.toString();
    }

    private List<String> tokenizeNarration(String rawNarration) {
        String redacted = piiRedactor.redact(rawNarration);
        if (redacted == null || redacted.isBlank()) {
            return List.of();
        }
        String[] parts = redacted.toLowerCase(Locale.ROOT).split("[^a-z0-9_]+");
        List<String> tokens = new ArrayList<>(parts.length);
        for (String part : parts) {
            if (!part.isBlank()) {
                tokens.add(part);
            }
        }
        return tokens;
    }

    private String normalizeField(String value, String fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        String redacted = piiRedactor.redact(value);
        return redacted.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", "_");
    }

    static float[] l2Normalize(float[] vector) {
        if (vector == null || vector.length != DIMENSIONS) {
            throw new IllegalArgumentException("Vector must have " + DIMENSIONS + " dimensions");
        }
        double sumSquares = 0.0;
        for (float v : vector) {
            if (Float.isFinite(v)) {
                sumSquares += (double) v * v;
            }
        }
        if (sumSquares <= 1e-12) {
            float[] unit = new float[DIMENSIONS];
            unit[0] = 1.0f;
            return unit;
        }
        float norm = (float) Math.sqrt(sumSquares);
        float[] normalized = new float[DIMENSIONS];
        for (int i = 0; i < vector.length; i++) {
            normalized[i] = Float.isFinite(vector[i]) ? vector[i] / norm : 0.0f;
        }
        return normalized;
    }

    private static void projectFeature(float[] vector, String feature, float weight) {
        byte[] digest = sha256(feature);
        ByteBuffer buf = ByteBuffer.wrap(digest);
        int rawBucket1 = buf.getInt();
        int rawBucket2 = buf.getInt();
        byte signBits = digest[8];

        int idx1 = Math.floorMod(rawBucket1, DIMENSIONS);
        int idx2 = Math.floorMod(rawBucket2, DIMENSIONS);
        float sign1 = (signBits & 0x01) == 0 ? 1.0f : -1.0f;
        float sign2 = (signBits & 0x02) == 0 ? 1.0f : -1.0f;

        vector[idx1] += sign1 * weight;
        vector[idx2] += sign2 * (weight * 0.5f);
    }

    private static byte[] sha256(String input) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
