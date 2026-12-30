package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.dto.CatalogEntry;
import com.hnp.privatechatbot.entity.KnowledgeDocument;
import com.hnp.privatechatbot.repository.DocumentJobRepository;
import com.hnp.privatechatbot.util.ControlledDocument;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Marks an older revision of a controlled document as superseded when a newer one is ready, and restores it when
 * the newer one is removed. The rule is cautious, because hiding a valid document is worse than keeping an old one:
 * both files must carry the same document number, a numeric revision and the same type, and the newer file must reach
 * every chatbot that uses the older one.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class DocumentValidityService {

    /** Published after a change of documents, assignments or catalog entries. */
    public record CatalogChanged() {
    }

    /** Only these types have one valid revision at a time. Contracts and tenders keep every file. */
    private static final Set<String> CONTROLLED_TYPES = controlledTypes();

    private final JdbcTemplate db;
    private final KnowledgeDocumentService documents;

    /** Turning this off restores every revision that was superseded automatically. */
    @Value("${app.rag.auto-supersede:true}")
    private boolean enabled = true;

    record Row(long id, String filename, String title, String type, String key, int revision, boolean usable,
               boolean verified, boolean global, boolean restrictedAudience,
               KnowledgeDocument.Validity validity, boolean locked, boolean external) {

        /** A number that was only read inside the text can belong to a referenced document. */
        boolean trusted() {
            return verified || CatalogExtractor.key(filename).contains(key);
        }

        boolean attachment() {
            return ControlledDocument.isAttachment(filename) || ControlledDocument.isAttachment(title);
        }

        /** Files that take part in the comparison of revisions. */
        boolean controlled() {
            return revision >= 0 && key.length() >= 3 && trusted() && !attachment();
        }
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onStart() {
        run();
    }

    /** After the commit, so a failure here can never undo the publication of a document. */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onChange(CatalogChanged event) {
        run();
    }

    private void run() {
        try {
            int changed = reconcile();
            if (changed > 0) log.info("Document validity updated for {} file(s)", changed);
        } catch (RuntimeException e) {
            log.warn("Document validity could not be updated", e);
        }
    }

    /** Applies the rule to all documents and returns the number of changed files. */
    public synchronized int reconcile() {
        List<Row> rows = load();
        Map<Long, Set<Long>> bots = assignments();
        Set<Long> publicBots = new HashSet<>(db.queryForList("SELECT id FROM chatbots WHERE public_access", Long.class));
        Set<Long> superseded = superseded(rows, bots, publicBots);
        int changed = 0;
        for (Row row : rows) {
            var target = superseded.contains(row.id()) ? KnowledgeDocument.Validity.SUPERSEDED : KnowledgeDocument.Validity.VALID;
            if (row.locked() || row.validity() == target) continue;
            try {
                documents.applyAutomaticValidity(row.id(), target);
                changed++;
            } catch (DocumentJobRepository.Revoked deleted) {
                log.debug("Document deleted during validity update: id={}", row.id());
            }
        }
        return changed;
    }

    private Set<Long> superseded(List<Row> rows, Map<Long, Set<Long>> bots, Set<Long> publicBots) {
        Set<Long> result = new HashSet<>();
        if (!enabled) return result;
        var groups = rows.stream().filter(Row::controlled).collect(Collectors.groupingBy(row -> row.type() + "/" + row.key()));
        for (List<Row> group : groups.values()) {
            for (Row older : group) {
                boolean replaced = group.stream().anyMatch(newer -> newer.revision() > older.revision() && newer.usable()
                        && !(newer.locked() && newer.validity() != KnowledgeDocument.Validity.VALID)
                        && covers(newer, older, bots, publicBots));
                if (replaced) result.add(older.id());
            }
        }
        return result;
    }

    /** Without this check a revision for one department or restricted audience would hide the document of other readers (A33). */
    private static boolean covers(Row newer, Row older, Map<Long, Set<Long>> bots, Set<Long> publicBots) {
        // Never allow a restricted-audience revision to automatically supersede an unrestricted revision (A33).
        if (newer.restrictedAudience() && !older.restrictedAudience()) {
            return false;
        }
        Set<Long> required = bots.getOrDefault(older.id(), Set.of());
        Set<Long> reached = bots.getOrDefault(newer.id(), Set.of());
        if (newer.global()) {
            // A public chatbot never reads global documents.
            return required.stream().filter(publicBots::contains).allMatch(reached::contains);
        }
        // An external document without chatbots can be reached by tags, which are not known here.
        return !older.global() && !(older.external() && required.isEmpty()) && reached.containsAll(required);
    }

    private List<Row> load() {
        return db.query("""
                SELECT d.id,d.original_filename,d.status,d.enabled,d.global_scope,d.restricted_audience,d.validity,d.validity_locked,d.stored_path,
                       m.document_type,m.normalized_number,m.revision,m.verified,m.title,m.document_number
                FROM knowledge_documents d LEFT JOIN document_metadata m ON m.document_id=d.id ORDER BY d.id
                """, (rs, i) -> {
            String type = rs.getString("document_type");
            String key = rs.getString("normalized_number");
            boolean known = type != null && key != null && CONTROLLED_TYPES.contains(type);
            // A full code such as IMS-PR-005 is controlled even when its type was removed or could not be read.
            boolean coded = type != null && key != null && ControlledDocument.isCode(rs.getString("document_number"));
            return new Row(rs.getLong("id"), rs.getString("original_filename"),
                    rs.getString("title") == null ? "" : rs.getString("title"), coded ? "CODE" : type == null ? "" : type, key == null ? "" : key,
                    known || coded ? CatalogEntry.revisionNumber(rs.getString("revision")) : -1,
                    rs.getBoolean("enabled") && "INDEXED".equals(rs.getString("status")),
                    rs.getBoolean("verified"), rs.getBoolean("global_scope"),
                    rs.getBoolean("restricted_audience"),
                    KnowledgeDocument.Validity.valueOf(rs.getString("validity")), rs.getBoolean("validity_locked"),
                    String.valueOf(rs.getString("stored_path")).startsWith("external://"));
        });
    }

    private Map<Long, Set<Long>> assignments() {
        Map<Long, Set<Long>> bots = new HashMap<>();
        db.query("SELECT document_id,chatbot_id FROM knowledge_document_chatbots", rs -> {
            bots.computeIfAbsent(rs.getLong(1), id -> new HashSet<>()).add(rs.getLong(2));
        });
        return bots;
    }

    private static Set<String> controlledTypes() {
        Set<String> types = new HashSet<>(ControlledDocument.NAMES.keySet());
        types.add("PROCEDURE");
        types.add("POLICY");
        return Set.copyOf(types);
    }
}
