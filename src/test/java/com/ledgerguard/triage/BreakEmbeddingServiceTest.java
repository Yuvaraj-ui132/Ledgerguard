package com.ledgerguard.triage;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.data.Offset.offset;

class BreakEmbeddingServiceTest {

    private final BreakEmbeddingService embeddingService = new BreakEmbeddingService(new PiiRedactor());

    @Test
    void generatesDeterministicL2Normalized64DimVectorsWithPiiRedaction() {
        String raw = "RAZORPAY MDR FEE DEDUCTION user@example.com PAN ABCDE1234F acct 123456789012";
        String normalized = embeddingService.normalizePattern("RAZORPAY", "AMOUNT_MISMATCH_BEYOND_TOLERANCE", raw);

        assertThat(normalized)
                .startsWith("provider=razorpay reason=amount_mismatch_beyond_tolerance")
                .doesNotContain("user@example.com")
                .doesNotContain("ABCDE1234F")
                .doesNotContain("123456789012");

        float[] first = embeddingService.embed("RAZORPAY", "AMOUNT_MISMATCH_BEYOND_TOLERANCE", raw);
        float[] second = embeddingService.embed("RAZORPAY", "AMOUNT_MISMATCH_BEYOND_TOLERANCE", raw);
        assertThat(first).hasSize(BreakEmbeddingService.DIMENSIONS);
        assertThat(second).containsExactly(first);

        double norm = 0.0;
        for (float v : first) {
            norm += (double) v * v;
        }
        assertThat(Math.sqrt(norm)).isCloseTo(1.0, offset(1e-5));

        String literal = embeddingService.toVectorLiteral(first);
        assertThat(literal).startsWith("[").endsWith("]");
        assertThat(literal.split(",")).hasSize(64);
    }

    @Test
    void assignsHigherCosineSimilarityToMatchingProviderAndTokens() {
        float[] query = embeddingService.embed(
                "RAZORPAY",
                "AMOUNT_MISMATCH_BEYOND_TOLERANCE",
                "Gateway MDR and GST fee deducted from merchant settlement"
        );
        float[] related = embeddingService.embed(
                "RAZORPAY",
                "AMOUNT_MISMATCH_BEYOND_TOLERANCE",
                "MDR and GST settlement fee short credit"
        );
        float[] unrelated = embeddingService.embed(
                "STRIPE",
                "TIMESTAMP_OUT_OF_WINDOW",
                "Delayed weekend wire payout batch"
        );

        assertThat(cosine(query, related)).isGreaterThan(cosine(query, unrelated));
    }

    private static double cosine(float[] a, float[] b) {
        double dot = 0.0;
        for (int i = 0; i < a.length; i++) {
            dot += (double) a[i] * b[i];
        }
        return dot;
    }
}
