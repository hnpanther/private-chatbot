package com.hnp.privatechatbot.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Optional pgVector search over private passages.
 * A missing column, a missing model, or a provider error leaves lexical search in place.
 */
@Service
@Slf4j
public class AttachmentVectorSearch {

    /** Text waiting for an embedding. The id is the passage primary key. */
    public record PassageVector(String id, String text) {}

    private static final int BATCH = 16;

    private final JdbcTemplate jdbc;
    private final ObjectProvider<EmbeddingModel> models;

    @Value("${app.rag.similarity-threshold:0.60}")
    private double similarityThreshold = 0.60;

    private volatile Boolean column;

    public AttachmentVectorSearch(JdbcTemplate jdbc, ObjectProvider<EmbeddingModel> models) {
        this.jdbc = jdbc;
        this.models = models;
    }

    /** Stores vectors when the PostgreSQL column exists. Failures are logged and ignored. */
    public void store(List<PassageVector> passages) {
        if (passages == null || passages.isEmpty() || !column()) {
            return;
        }
        EmbeddingModel model = models.getIfAvailable();
        if (model == null) {
            return;
        }
        try {
            for (int start = 0; start < passages.size(); start += BATCH) {
                List<PassageVector> batch = passages.subList(start, Math.min(passages.size(), start + BATCH));
                List<float[]> vectors = model.embed(batch.stream().map(PassageVector::text).toList());
                if (vectors.size() != batch.size()) {
                    log.warn("Private embedding batch was incomplete; lexical search remains available");
                    return;
                }
                jdbc.batchUpdate(
                        "UPDATE attachment_chunks SET embedding = ?::vector WHERE id = ?",
                        new org.springframework.jdbc.core.BatchPreparedStatementSetter() {
                            @Override
                            public void setValues(java.sql.PreparedStatement ps, int i) throws java.sql.SQLException {
                                ps.setString(1, Arrays.toString(vectors.get(i)));
                                ps.setString(2, batch.get(i).id());
                            }

                            @Override
                            public int getBatchSize() {
                                return batch.size();
                            }
                        });
            }
        } catch (RuntimeException ex) {
            log.warn("Private embeddings were not stored ({})", ex.getClass().getSimpleName());
        }
    }

    /**
     * Similarity scores for passages the caller already limited by owner and attachment.
     * The threshold is applied here and only to this semantic list.
     */
    public Map<String, Double> search(long ownerId, List<String> attachmentIds, String query, int limit) {
        if (query == null || query.isBlank() || attachmentIds == null || attachmentIds.isEmpty() || !column()) {
            return Map.of();
        }
        EmbeddingModel model = models.getIfAvailable();
        if (model == null) {
            return Map.of();
        }
        try {
            List<float[]> vectors = model.embed(List.of(query));
            if (vectors.isEmpty()) {
                return Map.of();
            }
            String literal = Arrays.toString(vectors.getFirst());
            StringBuilder sql = new StringBuilder("""
                    SELECT id, 1 - (embedding <=> ?::vector) AS score
                    FROM attachment_chunks
                    WHERE owner_id = ? AND embedding IS NOT NULL AND attachment_id IN (
                    """);
            List<Object> args = new ArrayList<>();
            args.add(literal);
            args.add(ownerId);
            for (int i = 0; i < attachmentIds.size(); i++) {
                if (i > 0) {
                    sql.append(',');
                }
                sql.append('?');
                args.add(attachmentIds.get(i));
            }
            sql.append(") AND 1 - (embedding <=> ?::vector) >= ? ORDER BY embedding <=> ?::vector LIMIT ?");
            args.add(literal);
            args.add(similarityThreshold);
            args.add(literal);
            args.add(Math.max(1, limit));
            Map<String, Double> scores = new LinkedHashMap<>();
            jdbc.query(sql.toString(), rs -> {
                scores.put(rs.getString("id"), rs.getDouble("score"));
            }, args.toArray());
            return scores;
        } catch (RuntimeException ex) {
            log.warn("Private semantic search failed ({})", ex.getClass().getSimpleName());
            return Map.of();
        }
    }

    private boolean column() {
        Boolean known = column;
        if (known != null) {
            return known;
        }
        try {
            Integer count = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM information_schema.columns
                    WHERE lower(table_name) = 'attachment_chunks' AND lower(column_name) = 'embedding'
                    """, Integer.class);
            column = count != null && count > 0;
        } catch (RuntimeException ex) {
            column = false;
        }
        return column;
    }
}
