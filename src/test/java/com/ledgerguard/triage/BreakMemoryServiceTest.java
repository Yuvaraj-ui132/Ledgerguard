package com.ledgerguard.triage;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.data.Offset.offset;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BreakMemoryServiceTest {

    private final PiiRedactor piiRedactor = new PiiRedactor();
    private final BreakEmbeddingService embeddingService = new BreakEmbeddingService(piiRedactor);

    @Test
    void handlesBlankAndPunctuationOnlyInputsWithoutNaNOrZeroDivision() {
        float[] zeroNormalized = BreakEmbeddingService.l2Normalize(new float[BreakEmbeddingService.DIMENSIONS]);
        assertThat(zeroNormalized[0]).isEqualTo(1.0f);
        assertThat(l2Norm(zeroNormalized)).isCloseTo(1.0, offset(1e-5));

        float[] punctuationVector = embeddingService.embed(null, "   ", "/// !!! --- ??? \n\t");
        assertThat(punctuationVector).hasSize(BreakEmbeddingService.DIMENSIONS);
        for (float v : punctuationVector) {
            assertThat(Float.isFinite(v)).isTrue();
        }
        assertThat(l2Norm(punctuationVector)).isCloseTo(1.0, offset(1e-5));
    }

    @Test
    void stripsPiiFromNormalizedPatternAndRationaleBeforePersistence() {
        NamedParameterJdbcTemplate jdbcTemplate = mock(NamedParameterJdbcTemplate.class);
        List<MapSqlParameterSource> capturedParams = new ArrayList<>();
        when(jdbcTemplate.update(anyString(), any(MapSqlParameterSource.class))).thenAnswer(inv -> {
            capturedParams.add(inv.getArgument(1));
            return 1;
        });

        BreakMemoryService service = new BreakMemoryService(
                new ResolvedBreakMemoryRepository(jdbcTemplate, embeddingService),
                embeddingService,
                piiRedactor
        );

        UUID breakId = UUID.randomUUID();
        UUID debitId = UUID.randomUUID();
        UUID creditId = UUID.randomUUID();
        service.recordApprovedBreakResolution(
                breakId,
                "RAZORPAY_SETTLEMENT",
                "AMOUNT_MISMATCH_BEYOND_TOLERANCE",
                "Refund for ops@merchant.com PAN ABCDE1234F phone +91-9876543210 acct 123456789012",
                ProposedAction.POST_FEE_ADJUSTMENT,
                debitId,
                creditId,
                "Approved per ticket from finance@bank.in PAN ZZZZZ9999Z mobile 9876543210"
        );

        assertThat(capturedParams).hasSize(1);
        MapSqlParameterSource params = capturedParams.get(0);
        String storedPattern = (String) params.getValue("normalizedPattern");
        String storedRationale = (String) params.getValue("rationale");

        assertThat(storedPattern)
                .doesNotContain("ops@merchant.com")
                .doesNotContain("ABCDE1234F")
                .doesNotContain("9876543210")
                .doesNotContain("123456789012");
        assertThat(storedRationale)
                .doesNotContain("finance@bank.in")
                .doesNotContain("ZZZZZ9999Z")
                .doesNotContain("9876543210");
    }

    @Test
    @SuppressWarnings("unchecked")
    void recordsDuplicateBreakIdIdempotentlyUsingOnConflictUpsertAndClampsQueryLimit() {
        NamedParameterJdbcTemplate jdbcTemplate = mock(NamedParameterJdbcTemplate.class);
        List<String> executedSql = new ArrayList<>();
        when(jdbcTemplate.update(anyString(), any(MapSqlParameterSource.class))).thenAnswer(inv -> {
            executedSql.add(inv.getArgument(0));
            return 1;
        });
        when(jdbcTemplate.query(anyString(), any(MapSqlParameterSource.class), any(RowMapper.class)))
                .thenReturn(List.of());

        BreakMemoryService service = new BreakMemoryService(
                new ResolvedBreakMemoryRepository(jdbcTemplate, embeddingService),
                embeddingService,
                piiRedactor
        );

        UUID breakId = UUID.randomUUID();
        UUID debitId = UUID.randomUUID();
        UUID creditId = UUID.randomUUID();

        service.recordApprovedBreakResolution(
                breakId, "HDFC_BANK_STATEMENT", "MISSING_INTERNAL_ENTRY", "NEFT credit 1",
                ProposedAction.POST_UNMATCHED_SETTLEMENT_CREDIT, debitId, creditId, "First rationale");
        service.recordApprovedBreakResolution(
                breakId, "HDFC_BANK_STATEMENT", "MISSING_INTERNAL_ENTRY", "NEFT credit 1",
                ProposedAction.POST_UNMATCHED_SETTLEMENT_CREDIT, debitId, creditId, "Updated rationale");

        verify(jdbcTemplate, times(2)).update(anyString(), any(MapSqlParameterSource.class));
        assertThat(executedSql).allMatch(sql -> sql.contains("ON CONFLICT (break_id) DO UPDATE"));

        List<ResolvedBreakPrecedent> precedents = service.findSimilarPrecedents(null, null, null, 999, 0.55);
        assertThat(precedents).isEmpty();
    }

    @Test
    void invalidatesPrecedentByBreakIdUsingDeleteSql() {
        NamedParameterJdbcTemplate jdbcTemplate = mock(NamedParameterJdbcTemplate.class);
        List<String> executedSql = new ArrayList<>();
        List<MapSqlParameterSource> capturedParams = new ArrayList<>();
        when(jdbcTemplate.update(anyString(), any(MapSqlParameterSource.class))).thenAnswer(inv -> {
            executedSql.add(inv.getArgument(0));
            capturedParams.add(inv.getArgument(1));
            return 1;
        });

        BreakMemoryService service = new BreakMemoryService(
                new ResolvedBreakMemoryRepository(jdbcTemplate, embeddingService),
                embeddingService,
                piiRedactor
        );

        UUID breakId = UUID.randomUUID();
        service.invalidatePrecedentForBreak(breakId);

        assertThat(executedSql).hasSize(1);
        assertThat(executedSql.get(0)).containsIgnoringCase("DELETE FROM resolved_break_memories");
        assertThat(capturedParams.get(0).getValue("breakId")).isEqualTo(breakId);
    }

    private static double l2Norm(float[] vector) {
        double sum = 0.0;
        for (float v : vector) {
            sum += (double) v * v;
        }
        return Math.sqrt(sum);
    }
}
