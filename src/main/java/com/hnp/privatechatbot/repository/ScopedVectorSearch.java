package com.hnp.privatechatbot.repository;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hnp.privatechatbot.entity.ChatBot;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * PostgreSQL {@code pgVector} semantic retrieval repository that pushes chatbot scope filtering
 * directly into the SQL {@code WHERE} clause prior to {@code ORDER BY embedding <=> ?::vector LIMIT ?}.
 *
 * <p>Implements Phase R1.1 of {@code RAG_IMPROVEMENT_PLAN.md}: prevents high-similarity chunks scoped
 * to other chatbots (e.g., an IMS chatbot sharing {@code vector_store} with a Tender chatbot) from
 * crowding out authorized semantic matches before Java post-filtering.
 */
@Repository
@Slf4j
public class ScopedVectorSearch {

    private static final ObjectMapper JSON = new ObjectMapper();

    static final String SCOPED_SIMILARITY_SQL = """
            SELECT id, content, metadata, 1 - (embedding <=> ?::vector) AS score
            FROM vector_store
            WHERE (
                  metadata->>'document_scope' = 'GLOBAL'
               OR (metadata->>'document_scope' = 'SCOPED'
                   AND (? <> '' AND ? = ANY (string_to_array(coalesce(metadata->>'assigned_chatbot_ids', ''), ','))))
               OR (metadata->>'document_scope' = 'SCOPED'
                   AND coalesce(metadata->>'assigned_chatbot_ids', '') = ''
                   AND (? <> '' AND string_to_array(coalesce(metadata->>'chatbot_id', ''), ',') && string_to_array(?, ',')))
               OR metadata->>'document_scope' IS NULL
            )
              AND coalesce(metadata->>'validity', 'VALID') = 'VALID'
              AND 1 - (embedding <=> ?::vector) >= ?
            ORDER BY embedding <=> ?::vector
            LIMIT ?
            """;

    /**
     * Strict SQL predicate for public unauthenticated chatbots: ONLY SCOPED rows explicitly assigned to this bot
     * via {@code assigned_chatbot_ids}. Shared {@code chatbot_id} filter tags are never trusted for public bots (A01).
     */
    static final String PUBLIC_SCOPED_SIMILARITY_SQL = """
            SELECT id, content, metadata, 1 - (embedding <=> ?::vector) AS score
            FROM vector_store
            WHERE metadata->>'document_scope' = 'SCOPED'
              AND (? <> '' AND ? = ANY (string_to_array(coalesce(metadata->>'assigned_chatbot_ids', ''), ',')))
              AND coalesce(metadata->>'validity', 'VALID') = 'VALID'
              AND 1 - (embedding <=> ?::vector) >= ?
            ORDER BY embedding <=> ?::vector
            LIMIT ?
            """;

    /** The validity rule of both statements. A question about earlier revisions replaces it. Drafts stay excluded. */
    private static final String VALID_ONLY = "coalesce(metadata->>'validity', 'VALID') = 'VALID'";
    private static final String WITH_SUPERSEDED = "coalesce(metadata->>'validity', 'VALID') <> 'DRAFT'";

    private final JdbcTemplate jdbc;
    private final ObjectProvider<EmbeddingModel> embeddingModelProvider;
    private final EmbeddingModel directEmbeddingModel;
    private volatile Boolean postgresSupported;

    @Autowired
    public ScopedVectorSearch(JdbcTemplate jdbc, ObjectProvider<EmbeddingModel> embeddingModelProvider) {
        this.jdbc = jdbc;
        this.embeddingModelProvider = embeddingModelProvider;
        this.directEmbeddingModel = null;
    }

    /** Direct constructor for unit tests supplying a mocked {@link JdbcTemplate} and {@link EmbeddingModel}. */
    public ScopedVectorSearch(JdbcTemplate jdbc, EmbeddingModel directEmbeddingModel) {
        this.jdbc = jdbc;
        this.embeddingModelProvider = null;
        this.directEmbeddingModel = directEmbeddingModel;
        this.postgresSupported = Boolean.TRUE;
    }

    /**
     * Returns true when both an {@link EmbeddingModel} and a PostgreSQL {@code pgVector} data source are active.
     * Automatically returns false on in-memory H2 test databases where {@code vector_store} is absent.
     */
    public boolean isAvailable() {
        if (jdbc == null || resolveEmbeddingModel() == null) {
            return false;
        }
        Boolean cached = postgresSupported;
        if (cached != null) {
            return cached;
        }
        DataSource ds = jdbc.getDataSource();
        if (ds == null) {
            return false;
        }
        try (Connection conn = ds.getConnection()) {
            String product = conn.getMetaData().getDatabaseProductName();
            boolean pg = product != null && product.toLowerCase(Locale.ROOT).contains("postgres");
            postgresSupported = pg;
            return pg;
        } catch (SQLException e) {
            log.debug("Could not inspect database product for ScopedVectorSearch: {}", e.getMessage());
            return false;
        }
    }

    /**
     * Embeds {@code query} once and retrieves the top semantic matches authorized for {@code bot}
     * directly from PostgreSQL {@code vector_store}. There is no transaction here on purpose: the embedding server
     * answers before a database connection is taken, so a slow server cannot exhaust the connection pool.
     */
    public List<Document> search(ChatBot bot,
                                 String query,
                                 Set<String> filterTags,
                                 double similarityThreshold,
                                 int topK) {
        return search(bot, query, filterTags, similarityThreshold, topK, false);
    }

    /** {@code history} also returns chunks of superseded revisions. */
    public List<Document> search(ChatBot bot,
                                 String query,
                                 Set<String> filterTags,
                                 double similarityThreshold,
                                 int topK,
                                 boolean history) {
        return search(bot, query, filterTags, similarityThreshold, topK, history, null);
    }

    /**
     * {@code allowed} limits the hits to these documents, or is null without a limit. The limit is part of the SQL, so
     * passages of other documents cannot use up the result.
     */
    public List<Document> search(ChatBot bot,
                                 String query,
                                 Set<String> filterTags,
                                 double similarityThreshold,
                                 int topK,
                                 boolean history,
                                 Set<Long> allowed) {
        if (allowed != null && allowed.isEmpty()) {
            return List.of();
        }
        EmbeddingModel model = resolveEmbeddingModel();
        if (model == null || query == null || query.isBlank() || topK <= 0) {
            return List.of();
        }

        float[] vector = model.embed(query);
        if (vector == null || vector.length == 0) {
            return List.of();
        }
        String vectorLiteral = formatVectorLiteral(vector);
        String botIdStr = (bot != null && bot.getId() != null) ? String.valueOf(bot.getId()) : "";
        String tagsCsv = (filterTags == null || filterTags.isEmpty()) ? "" : String.join(",", filterTags);
        // Over-fetch only when legacy untagged/JSON-array rows without document_scope must be tag-filtered in Java
        int sqlLimit = tagsCsv.isEmpty() ? Math.max(1, topK) : Math.max(1, topK * 5);

        boolean publicBot = bot != null && bot.isPublicAccess();
        String scoped = publicBot ? PUBLIC_SCOPED_SIMILARITY_SQL : SCOPED_SIMILARITY_SQL;
        String validity = history ? WITH_SUPERSEDED : VALID_ONLY;
        // Numbers only, so the list can be a constant of the statement.
        String sql = scoped.replace(VALID_ONLY, allowed == null ? validity : validity + " AND metadata->>'document_id' IN ("
                + allowed.stream().map(id -> "'" + id + "'").collect(java.util.stream.Collectors.joining(",")) + ")");

        return jdbc.query(connection -> {
            var ps = connection.prepareStatement(sql);
            ps.setQueryTimeout(10);
            if (publicBot) {
                ps.setString(1, vectorLiteral);
                ps.setString(2, botIdStr);
                ps.setString(3, botIdStr);
                ps.setString(4, vectorLiteral);
                ps.setDouble(5, similarityThreshold);
                ps.setString(6, vectorLiteral);
                ps.setInt(7, sqlLimit);
            } else {
                ps.setString(1, vectorLiteral);
                ps.setString(2, botIdStr);
                ps.setString(3, botIdStr);
                ps.setString(4, tagsCsv);
                ps.setString(5, tagsCsv);
                ps.setString(6, vectorLiteral);
                ps.setDouble(7, similarityThreshold);
                ps.setString(8, vectorLiteral);
                ps.setInt(9, sqlLimit);
            }
            return ps;
        }, rs -> {
            List<Document> out = new ArrayList<>();
            while (rs.next()) {
                String content = rs.getString("content");
                if (content == null || content.isBlank()) {
                    continue;
                }
                String rawMeta = rs.getString("metadata");
                Map<String, Object> meta = parseMetadata(rawMeta);
                double score = rs.getDouble("score");
                out.add(Document.builder()
                        .id(rs.getString("id"))
                        .text(content)
                        .metadata(meta)
                        .score(score)
                        .build());
            }
            return out;
        });
    }

    private EmbeddingModel resolveEmbeddingModel() {
        if (directEmbeddingModel != null) {
            return directEmbeddingModel;
        }
        return embeddingModelProvider != null ? embeddingModelProvider.getIfAvailable() : null;
    }

    static String formatVectorLiteral(float[] embedding) {
        StringBuilder sb = new StringBuilder(embedding.length * 10 + 2);
        sb.append('[');
        for (int i = 0; i < embedding.length; i++) {
            float v = embedding[i];
            if (!Float.isFinite(v)) {
                throw new IllegalArgumentException("Non-finite embedding value at index " + i);
            }
            if (i > 0) {
                sb.append(',');
            }
            sb.append(v);
        }
        sb.append(']');
        return sb.toString();
    }

    private static Map<String, Object> parseMetadata(String rawMeta) throws SQLException {
        if (rawMeta == null || rawMeta.isBlank()) {
            return Map.of();
        }
        try {
            Map<String, Object> parsed = JSON.readValue(rawMeta, new TypeReference<>() {});
            return parsed != null ? parsed : Map.of();
        } catch (JsonProcessingException e) {
            throw new SQLException("Invalid vector_store metadata JSON", e);
        }
    }
}
