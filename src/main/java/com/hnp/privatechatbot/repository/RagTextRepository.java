package com.hnp.privatechatbot.repository;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.document.Document;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

/** Searches local pgVector passages without calling the embedding provider. */
@Repository
public class RagTextRepository {
    private static final ObjectMapper JSON = new ObjectMapper();
    /** The index finds passages with the same number, and the expression checks the exact form. */
    private static final String EXACT = """
            SELECT id, content, metadata FROM vector_store
            WHERE translate(content, '۰۱۲۳۴۵۶۷۸۹٠١٢٣٤٥٦٧٨٩', '01234567890123456789') ~ ? AND (%s)
            ORDER BY id
            """;
    private static final String ONE_NUMBER = "numbers @> ARRAY[?]::text[]";
    /** A mobile number in one, two or three groups, with or without its prefix: 09121234567, 0912 123 4567, 0912-1234567. */
    private static final String MOBILE = "numbers && ARRAY[?,?,?,?]::text[] OR numbers @> ARRAY[?]::text[] OR (numbers @> ARRAY[?]::text[] "
            + "AND (numbers @> ARRAY[?]::text[] OR numbers && ARRAY[?,?,?,?]::text[]))";
    // Columns of V14. Weight D is the file name. It only decides between passages without a match in the text.
    private static final String TEXT = """
            SELECT id, content, metadata FROM vector_store, to_tsquery('simple', ?) AS terms
            WHERE search_text @@ terms
            ORDER BY ts_rank('{0,0,0,1}', search_text, terms) DESC, id
            """;
    private final JdbcTemplate jdbc;

    /** Use the application data source shared with pgVector. */
    public RagTextRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Inspect only the first lines of the matched in-app worksheet to verify its column layout. */
    public String worksheetHeader(long documentId, String page) {
        return jdbc.query("""
                SELECT left(content, 512) FROM vector_store
                WHERE metadata->>'document_id' = ? AND coalesce(metadata->>'page', '') = ?
                ORDER BY (metadata->>'chunk_index')::int LIMIT 1
                """, rs -> {
            if (!rs.next()) return "";
            String first = rs.getString(1);
            return first == null ? "" : first.lines().limit(2).collect(java.util.stream.Collectors.joining(" "));
        }, Long.toString(documentId), page);
    }

    /**
     * Stream candidates so out-of-scope documents cannot exhaust the authorized result limit.
     *
     * @param words search words, or with an identifier its number, or the three groups of a mobile number
     */
    @Transactional(readOnly = true)
    public List<Document> search(String identifier, List<String> words, int limit,
                                 UnaryOperator<Document> authorizedPassage) {
        if (words.isEmpty()) return List.of();
        if (identifier == null) return execute(TEXT, List.of(String.join(" | ", words)), limit, authorizedPassage);
        List<String> values = new ArrayList<>(List.of(identifier));
        if (words.size() == 1) {
            values.addAll(words);
        } else {
            String operator = words.get(0);
            String middle = words.get(1);
            String last = words.get(2);
            for (String prefix : PREFIXES) values.add(prefix + operator + middle + last);
            values.add(middle + last);
            values.add(last);
            values.add(middle);
            for (String prefix : PREFIXES) values.add(prefix + operator + middle);
        }
        return execute(EXACT.formatted(words.size() == 1 ? ONE_NUMBER : MOBILE), values, limit, authorizedPassage);
    }

    private static final List<String> PREFIXES = List.of("", "0", "98", "0098");

    /** Filter authorized file IDs in SQL before computing the keyword result budget. */
    @Transactional(readOnly = true)
    public List<Document> scoped(List<Long> ids, List<String> words, int limit) {
        if (ids.isEmpty() || words.isEmpty()) return List.of();
        String placeholders = String.join(",", java.util.Collections.nCopies(ids.size(), "?"));
        String sql = TEXT.replace("ORDER BY", "AND metadata->>'document_id' IN (" + placeholders + ") ORDER BY");
        List<String> values = new ArrayList<>(List.of(String.join(" | ", words)));
        ids.forEach(id -> values.add(id.toString()));
        return execute(sql, values, limit, UnaryOperator.identity());
    }

    /**
     * Loads adjacent chunks by {@code document_id} and 0-based {@code chunk_index} values for
     * same-section neighbor expansion (Phase R1.4).
     */
    @Transactional(readOnly = true)
    public List<Document> findChunksByIndices(long documentId, java.util.Collection<Integer> chunkIndices) {
        if (chunkIndices == null || chunkIndices.isEmpty()) return List.of();
        List<Integer> sortedIndices = chunkIndices.stream()
                .filter(java.util.Objects::nonNull)
                .filter(idx -> idx >= 0)
                .distinct()
                .sorted()
                .toList();
        if (sortedIndices.isEmpty()) return List.of();

        String placeholders = String.join(",", java.util.Collections.nCopies(sortedIndices.size(), "?"));
        String sql = """
                SELECT id, content, metadata FROM vector_store
                WHERE metadata->>'document_id' = ?
                  AND (metadata->>'chunk_index') ~ '^[0-9]+$'
                  AND (metadata->>'chunk_index')::int IN (""" + placeholders + ") ORDER BY (metadata->>'chunk_index')::int";

        return jdbc.query(connection -> {
            var ps = connection.prepareStatement(sql);
            ps.setQueryTimeout(5);
            ps.setString(1, Long.toString(documentId));
            for (int i = 0; i < sortedIndices.size(); i++) {
                ps.setInt(2 + i, sortedIndices.get(i));
            }
            return ps;
        }, rs -> {
            List<Document> out = new ArrayList<>();
            while (rs.next()) {
                String text = rs.getString("content");
                if (text == null || text.isBlank()) continue;
                String raw = rs.getString("metadata");
                try {
                    Map<String, Object> metadata = raw == null ? Map.of() : JSON.readValue(raw, new TypeReference<>() {});
                    out.add(Document.builder()
                            .id(rs.getString("id"))
                            .text(text)
                            .metadata(metadata != null ? metadata : Map.of())
                            .build());
                } catch (JsonProcessingException e) {
                    throw new SQLException("Invalid vector metadata", e);
                }
            }
            return out;
        });
    }

    /** Every chunk of one document in reading order. The caller checks the scope of each chunk. */
    public List<Document> wholeDocument(long documentId) {
        return jdbc.query("""
                SELECT id, content, metadata FROM vector_store
                WHERE metadata->>'document_id' = ? AND (metadata->>'chunk_index') ~ '^[0-9]+$'
                ORDER BY (metadata->>'chunk_index')::int
                """, rs -> {
            List<Document> chunks = new ArrayList<>();
            while (rs.next()) {
                String text = rs.getString("content");
                if (text == null || text.isBlank()) continue;
                try {
                    Map<String, Object> metadata = JSON.readValue(rs.getString("metadata"), new TypeReference<>() {});
                    chunks.add(Document.builder().id(rs.getString("id")).text(text).metadata(metadata).build());
                } catch (JsonProcessingException e) {
                    throw new SQLException("Invalid vector metadata", e);
                }
            }
            return chunks;
        }, Long.toString(documentId));
    }

    /** Bind text and identifiers separately from SQL and close the cursor at the result budget. */
    private List<Document> execute(String sql, List<String> values, int limit,
                                   UnaryOperator<Document> authorizedPassage) {
        return jdbc.query(connection -> {
            var statement = connection.prepareStatement(sql);
            statement.setFetchSize(64);
            statement.setQueryTimeout(5);
            for (int i = 0; i < values.size(); i++) statement.setString(1 + i, values.get(i));
            return statement;
        }, rs -> {
            List<Document> passages = new ArrayList<>();
            while (passages.size() < limit && rs.next()) {
                String text = rs.getString("content");
                if (text == null || text.isBlank()) continue;
                String raw = rs.getString("metadata");
                try {
                    Map<String, Object> metadata = raw == null ? Map.of() : JSON.readValue(raw, new TypeReference<>() {});
                    if (metadata == null) continue;
                    Document doc = Document.builder().id(rs.getString("id")).text(text).metadata(metadata).build();
                    Document passage = authorizedPassage.apply(doc);
                    if (passage != null) passages.add(passage);
                } catch (JsonProcessingException e) {
                    throw new SQLException("Invalid vector metadata", e);
                }
            }
            return passages;
        });
    }
}
