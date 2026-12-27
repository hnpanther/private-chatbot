package com.hnp.privatechatbot.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * Low-level JDBC writer/deleter for PostgreSQL {@code pgVector} ({@code vector_store} table),
 * enabling external pipelines to insert pre-computed embedding vectors directly without
 * re-invoking an LLM embedding model.
 */
@Component
@Slf4j
public class PgVectorJdbcChunkStore {

    /** Single pre-embedded vector row ready for direct insertion into {@code vector_store}. */
    public record VectorRow(
            String uuid,
            String content,
            Map<String, Object> metadata,
            List<Double> embedding
    ) {}

    private static final String UPSERT_SQL = """
            INSERT INTO vector_store (id, content, metadata, embedding)
            VALUES (?::uuid, ?, ?::jsonb, ?::vector)
            ON CONFLICT (id) DO UPDATE
               SET content   = EXCLUDED.content,
                   metadata  = EXCLUDED.metadata,
                   embedding = EXCLUDED.embedding
            """;

    private static final String DELETE_SQL = "DELETE FROM vector_store WHERE id = ?::uuid";

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Value("${spring.ai.vectorstore.pgvector.dimensions:1024}")
    private int expectedDimensions = 1024;

    @Autowired
    public PgVectorJdbcChunkStore(@Autowired(required = false) JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public int getExpectedDimensions() {
        return expectedDimensions;
    }

    public void setExpectedDimensions(int expectedDimensions) {
        this.expectedDimensions = expectedDimensions;
    }

    /**
     * Validates vector dimensions and finite numeric values before batch-upserting pre-embedded chunks
     * directly into PostgreSQL {@code vector_store}.
     */
    public void upsertPreEmbeddedRows(List<VectorRow> rows) {
        if (rows == null || rows.isEmpty()) {
            return;
        }
        // Validate every vector upfront so malformed payloads fail atomically before touching SQL
        for (int i = 0; i < rows.size(); i++) {
            VectorRow row = rows.get(i);
            validateEmbedding(row.embedding(), i);
        }

        if (jdbcTemplate == null) {
            throw new IllegalStateException("JdbcTemplate is not available for pgVector insertion");
        }

        jdbcTemplate.batchUpdate(UPSERT_SQL, rows, 50, (ps, row) -> {
            ps.setString(1, row.uuid());
            ps.setString(2, row.content());
            ps.setString(3, toJson(row.metadata()));
            ps.setString(4, formatVectorLiteral(row.embedding()));
        });
        log.debug("Upserted {} pre-embedded chunk(s) directly into pgVector vector_store", rows.size());
    }

    /** Deletes vector rows by UUID directly via JDBC. */
    public void deleteByIds(List<String> uuids) {
        if (jdbcTemplate == null || uuids == null || uuids.isEmpty()) {
            return;
        }
        jdbcTemplate.batchUpdate(DELETE_SQL, uuids, 100, (ps, id) -> ps.setString(1, id));
    }

    /** Validates that a vector matches {@link #expectedDimensions} and contains only finite numbers. */
    public void validateEmbedding(List<Double> embedding, int chunkIndex) {
        if (embedding == null || embedding.isEmpty()) {
            throw new IllegalArgumentException("Chunk " + chunkIndex + " is missing an embedding vector");
        }
        if (expectedDimensions > 0 && embedding.size() != expectedDimensions) {
            throw new IllegalArgumentException(
                    "Invalid embedding dimension at chunk " + chunkIndex + ": expected "
                            + expectedDimensions + " floats, received " + embedding.size());
        }
        boolean zero = true;
        for (int j = 0; j < embedding.size(); j++) {
            Double val = embedding.get(j);
            // pgvector stores 32-bit numbers, so a finite double can still be infinite there.
            zero &= val != null && val.floatValue() == 0f;
            if (val == null || !Float.isFinite(val.floatValue())) {
                throw new IllegalArgumentException(
                        "Invalid non-finite float value at chunk " + chunkIndex + ", index " + j);
            }
        }
        if (zero) {
            throw new IllegalArgumentException("The embedding of chunk " + chunkIndex + " contains only zeros and has no direction");
        }
    }

    /** Formats a validated numeric vector into pgVector bracket literal {@code "[0.1,-0.2,...]"}. */
    static String formatVectorLiteral(List<Double> embedding) {
        StringBuilder sb = new StringBuilder(embedding.size() * 10 + 2);
        sb.append('[');
        for (int i = 0; i < embedding.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(embedding.get(i).doubleValue());
        }
        sb.append(']');
        return sb.toString();
    }

    private String toJson(Map<String, Object> metadata) {
        try {
            return objectMapper.writeValueAsString(metadata != null ? metadata : Map.of());
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Failed serializing chunk metadata to JSON", e);
        }
    }
}
