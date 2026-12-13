package com.ledgerguard.triage;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;

@Repository
@RequiredArgsConstructor
class ResolvedBreakMemoryRepository {

    private static final String UPSERT_SQL = """
            INSERT INTO resolved_break_memories (
                id,
                break_id,
                provider,
                break_reason,
                normalized_pattern,
                approved_action,
                debit_account_id,
                credit_account_id,
                rationale,
                embedding,
                created_at
            ) VALUES (
                :id,
                :breakId,
                :provider,
                :breakReason,
                :normalizedPattern,
                :approvedAction,
                :debitAccountId,
                :creditAccountId,
                :rationale,
                CAST(:embedding AS vector),
                NOW()
            )
            ON CONFLICT (break_id) DO UPDATE SET
                provider = EXCLUDED.provider,
                break_reason = EXCLUDED.break_reason,
                normalized_pattern = EXCLUDED.normalized_pattern,
                approved_action = EXCLUDED.approved_action,
                debit_account_id = EXCLUDED.debit_account_id,
                credit_account_id = EXCLUDED.credit_account_id,
                rationale = EXCLUDED.rationale,
                embedding = EXCLUDED.embedding
            """;

    private static final String FIND_TOP_SIMILAR_SQL = """
            SELECT
                id,
                break_id,
                provider,
                break_reason,
                normalized_pattern,
                approved_action,
                debit_account_id,
                credit_account_id,
                rationale,
                1 - (embedding <=> CAST(:queryVector AS vector)) AS similarity
            FROM resolved_break_memories
            ORDER BY embedding <=> CAST(:queryVector AS vector) ASC
            LIMIT :limit
            """;

    private static final String DELETE_BY_BREAK_ID_SQL = """
            DELETE FROM resolved_break_memories
            WHERE break_id = :breakId
            """;

    private final NamedParameterJdbcTemplate jdbcTemplate;
    private final BreakEmbeddingService embeddingService;

    void upsertMemory(
            UUID id,
            UUID breakId,
            String provider,
            String breakReason,
            String normalizedPattern,
            String approvedAction,
            UUID debitAccountId,
            UUID creditAccountId,
            String rationale,
            float[] embedding) {
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("id", id != null ? id : UUID.randomUUID())
                .addValue("breakId", breakId)
                .addValue("provider", provider)
                .addValue("breakReason", breakReason)
                .addValue("normalizedPattern", normalizedPattern)
                .addValue("approvedAction", approvedAction)
                .addValue("debitAccountId", debitAccountId)
                .addValue("creditAccountId", creditAccountId)
                .addValue("rationale", rationale)
                .addValue("embedding", embeddingService.toVectorLiteral(embedding));
        jdbcTemplate.update(UPSERT_SQL, params);
    }

    List<ResolvedBreakPrecedent> findTopSimilar(float[] queryVector, int limit) {
        int boundedLimit = Math.max(1, limit);
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("queryVector", embeddingService.toVectorLiteral(queryVector))
                .addValue("limit", boundedLimit);

        return jdbcTemplate.query(FIND_TOP_SIMILAR_SQL, params, (rs, rowNum) -> new ResolvedBreakPrecedent(
                rs.getObject("id", UUID.class),
                rs.getObject("break_id", UUID.class),
                rs.getString("provider"),
                rs.getString("break_reason"),
                rs.getString("normalized_pattern"),
                rs.getString("approved_action"),
                rs.getObject("debit_account_id", UUID.class),
                rs.getObject("credit_account_id", UUID.class),
                rs.getString("rationale"),
                rs.getDouble("similarity")
        ));
    }

    int deleteByBreakId(UUID breakId) {
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("breakId", breakId);
        return jdbcTemplate.update(DELETE_BY_BREAK_ID_SQL, params);
    }
}
