package com.hnp.privatechatbot.repository;

import com.hnp.privatechatbot.dto.CatalogEntry;
import com.hnp.privatechatbot.util.ControlledDocument;
import com.hnp.privatechatbot.util.TextSearch;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.document.Document;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;

/** JDBC projections keep catalog scans independent of the large vector ID lists on document entities. */
@Repository
@RequiredArgsConstructor
public class DocumentCatalogRepository {
    private final JdbcTemplate db;
    private static final String SELECT = """
            SELECT d.id,d.original_filename,d.chunk_count,d.validity,m.*,
                (SELECT string_agg(l.type_code, ',') FROM document_type_links l WHERE l.document_id=d.id) AS types
            FROM knowledge_documents d
            JOIN document_metadata m ON m.document_id=d.id WHERE d.status='INDEXED'
            """;
    private static final RowMapper<CatalogEntry> ROW = (rs, i) -> new CatalogEntry(
            rs.getLong("id"), rs.getString("original_filename"), rs.getInt("chunk_count"),
            rs.getString("document_type"), rs.getString("document_number"), rs.getString("normalized_number"),
            rs.getString("title"), rs.getString("subject"), rs.getString("revision"), rs.getString("summary"),
            rs.getString("keywords"), rs.getString("attributes"), rs.getInt("confidence"),
            rs.getBoolean("verified"), rs.getString("source_page"),
            rs.getString("types") == null ? List.of(rs.getString("document_type")) : List.of(rs.getString("types").split(",")),
            "SUPERSEDED".equals(rs.getString("validity")));

    /** Disabled files are left out here, so inventory answers and counts ignore them as well. */
    private static final String VALID = " AND d.validity='VALID' ";
    /** A draft is never used, not even for a question about earlier revisions. */
    private static final String VALID_OR_SUPERSEDED = " AND d.validity<>'DRAFT' ";
    private static final String SCOPE = """
            AND d.enabled AND (d.global_scope OR EXISTS (SELECT 1 FROM knowledge_document_chatbots a
                WHERE a.document_id=d.id AND a.chatbot_id=?))
            AND (?='' OR EXISTS (SELECT 1 FROM document_type_links t WHERE t.document_id=d.id AND t.type_code=?))
            """;

    /** Use live assignments before grouping. A detached file cannot contribute a subject or a count. */
    public List<CatalogEntry> visible(long botId, String type) {
        return select(botId, type, List.of());
    }

    /** Push identifier selection into SQL so a single question does not load every cover. */
    public List<CatalogEntry> select(long botId, String type, List<String> keys) {
        return select(botId, type, keys, false);
    }

    /** {@code history} also returns superseded revisions. */
    public List<CatalogEntry> select(long botId, String type, List<String> keys, boolean history) {
        var parameters = new java.util.ArrayList<Object>(List.of(botId, type, type));
        String sql = SELECT + SCOPE + (history ? VALID_OR_SUPERSEDED : VALID);
        if (!keys.isEmpty()) {
            sql += " AND m.normalized_number IN (" + String.join(",", java.util.Collections.nCopies(keys.size(), "?")) + ")";
            parameters.addAll(keys);
        }
        return db.query(sql + " ORDER BY m.document_type,m.normalized_number,d.id", ROW, parameters.toArray());
    }

    /** Count authorized files for diagnostics without loading their contents. */
    public int countVisible(long botId, String type) {
        return db.queryForObject("SELECT count(*) FROM (" + SELECT + SCOPE + VALID + ") scoped", Integer.class, botId, type, type);
    }

    /** For the administrator review page only. */
    public List<CatalogEntry> all() {
        return db.query(SELECT, ROW);
    }

    /** Rows of the given documents, for one page of the administrator list. */
    public List<CatalogEntry> forDocuments(java.util.Collection<Long> ids) {
        if (ids.isEmpty()) return List.of();
        return db.query(SELECT + " AND d.id IN (" + String.join(",", java.util.Collections.nCopies(ids.size(), "?")) + ")",
                ROW, ids.toArray());
    }

    /** Candidate for backfill using existing passages only. */
    public record Pending(long id, String filename, int count) {}

    /** A keyset cursor permits a bounded startup scan even if a damaged document is skipped. */
    public List<Pending> pending(long after, boolean rebuild) {
        return db.query("""
                SELECT d.id,d.original_filename,d.chunk_count FROM knowledge_documents d
                LEFT JOIN document_metadata m ON m.document_id=d.id
                WHERE d.id>? AND d.status='INDEXED' AND (m.document_id IS NULL OR
                (NOT m.verified AND (? OR m.updated_at<d.indexed_at))) ORDER BY d.id LIMIT 50
                """, (rs,i) -> new Pending(rs.getLong(1),rs.getString(2),rs.getInt(3)), after,rebuild);
    }

    /** PostgreSQL stores page coordinates in the original pgVector metadata. */
    public List<Document> cover(long id) {
        return db.query("""
                SELECT left(content,4000),metadata->>'page',metadata->>'chunk_index'
                FROM vector_store WHERE metadata->>'document_id'=? AND content IS NOT NULL
                ORDER BY (metadata->>'chunk_index')::integer LIMIT 8
                """, (rs,i) -> new Document(rs.getString(1), rs.getString(2) == null
                ? Map.of("chunk_index", i) : Map.of("page", rs.getString(2))), String.valueOf(id));
    }

    /** Main type before a review, or an empty text for a document without an entry. */
    public String mainType(long id) {
        return db.queryForList("SELECT document_type FROM document_metadata WHERE document_id=?", String.class, id)
                .stream().findFirst().orElse("");
    }

    /** The administrator may have created a management system type before V11 did, with the same name and another code. */
    private String sameName(String code) {
        String name = ControlledDocument.NAMES.get(code);
        return name == null ? code : db.queryForList("SELECT code FROM document_types WHERE normalized_name=?", String.class,
                TextSearch.compact(name)).stream().findFirst().orElse(code);
    }

    /** Serialize writes per file and never let a background refresh overwrite a reviewed entry. */
    @Transactional
    public void save(CatalogEntry row) {
        if (db.queryForList("SELECT id FROM knowledge_documents WHERE id=? AND status='INDEXED' FOR UPDATE",
                Long.class, row.id()).isEmpty()) return;
        var flags = db.queryForList("SELECT verified FROM document_metadata WHERE document_id=?", Boolean.class, row.id());
        if (!flags.isEmpty() && flags.getFirst() && !row.verified()) return;
        if (!flags.isEmpty()) db.update("DELETE FROM document_metadata WHERE document_id=?", row.id());
        // The administrator may have deleted a type that the automatic extraction still recognizes.
        var known = db.queryForList("SELECT code FROM document_types", String.class);
        var types = row.types().stream().map(code -> known.contains(code) ? code : sameName(code))
                .filter(known::contains).distinct().toList();
        if (types.isEmpty()) types = List.of("OTHER");
        String main = types.contains(row.type()) ? row.type() : types.getFirst();
        db.update("""
                INSERT INTO document_metadata(document_id,document_type,document_number,normalized_number,title,
                    subject,revision,summary,keywords,attributes,confidence,verified,source_page)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, row.id(),main,row.number(),row.key(),row.title(),row.subject(),row.revision(),
                row.summary(),row.keywords(),row.attributes(),row.confidence(),row.verified(),row.location());
        db.update("DELETE FROM document_type_links WHERE document_id=?", row.id());
        for (String type : types) {
            db.update("INSERT INTO document_type_links(document_id,type_code) VALUES (?,?)", row.id(), type);
        }
    }
}
