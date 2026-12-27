package com.hnp.privatechatbot.repository;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.*;

/** Durable queue with token-fenced leases. No lock is held during OCR or model calls. */
@Repository
@RequiredArgsConstructor
public class DocumentJobRepository {
    private final JdbcTemplate db;
    private static final int LEASE_SECONDS = 120;
    /** A document that stops the server this often is not started again without an administrator. */
    static final int MAX_CRASHES = 3;
    private static final String DUE = """
            ((state='QUEUED' AND available_at<=CURRENT_TIMESTAMP AND
                (owner_token IS NULL OR lease_until<=CURRENT_TIMESTAMP))
            OR (state='RUNNING' AND lease_until<=CURRENT_TIMESTAMP))
            """;

    /** Only safe display fields are returned to the document manager. */
    public record View(String state, String stage, int priority, int progress, int attempts,
                       String failure, LocalDateTime availableAt) {}

    /** A unique worker identity for one attempt, including a recovered attempt. */
    public record Ticket(long id, String token, int attempt, String kind) {}

    /** Raised at a checkpoint when pause, deletion or a successor revoked this attempt. */
    public static final class Revoked extends RuntimeException {}

    /** Use one clock for retries and ownership across application nodes. */
    private LocalDateTime now() {
        return db.queryForObject("SELECT CURRENT_TIMESTAMP", Timestamp.class).toLocalDateTime();
    }

    /** Serialize registration across nodes so simultaneous uploads cannot pass the same digest check. */
    public void lockRegistration() {
        db.queryForObject("SELECT id FROM document_registration_lock WHERE id=1 FOR UPDATE", Integer.class);
    }

    /** Serialize scope changes, deletion and publication in the same order. */
    public void lockDocument(long id) {
        if (db.queryForList("SELECT id FROM knowledge_documents WHERE id=? FOR UPDATE", Long.class,id).isEmpty()) {
            throw new Revoked();
        }
    }

    /** Replace an explicit reindex request and invalidate every older checkpoint. */
    @Transactional
    public void reset(long id) {
        lockDocument(id);
        if (!db.queryForList("""
                SELECT document_id FROM document_jobs WHERE document_id=? AND state IN ('RUNNING','QUEUED','PAUSED')
                FOR UPDATE
                """,Long.class,id).isEmpty()) throw new IllegalStateException("Document already scheduled");
        db.update("DELETE FROM document_jobs WHERE document_id=?", id);
        db.update("INSERT INTO document_jobs(document_id,state,stage) VALUES (?,'QUEUED','WAITING')", id);
    }

    /** Low-priority catalog work never replaces paused, failed or running indexing work. */
    @Transactional
    public boolean queueCatalog(long id, boolean enrich) {
        lockDocument(id);
        var states = db.queryForList("SELECT state FROM document_jobs WHERE document_id=? FOR UPDATE",String.class,id);
        if (!states.isEmpty() && !"DONE".equals(states.getFirst())) return false;
        db.update("DELETE FROM document_jobs WHERE document_id=?",id);
        return db.update("""
                INSERT INTO document_jobs(document_id,kind,state,stage,priority)
                SELECT id,?,'QUEUED','METADATA',0 FROM knowledge_documents WHERE id=? AND status='INDEXED'
                """,enrich ? "ENRICH" : "CATALOG",id) == 1;
    }

    /**
     * Queues a native document for low-priority background re-chunking and re-embedding (Phase R1.2 "Re-index all")
     * without interrupting active/paused jobs or removing the currently published vectors until swap completion.
     */
    @Transactional
    public boolean queueLowPriorityReindex(long id) {
        lockDocument(id);
        var states = db.queryForList("SELECT state FROM document_jobs WHERE document_id=? FOR UPDATE", String.class, id);
        if (!states.isEmpty() && Set.of("RUNNING", "QUEUED", "PAUSED").contains(states.getFirst())) {
            return false;
        }
        db.update("DELETE FROM document_jobs WHERE document_id=?", id);
        return db.update("""
                INSERT INTO document_jobs(document_id, kind, state, stage, priority)
                VALUES (?, 'INDEX', 'QUEUED', 'WAITING', 0)
                """, id) == 1;
    }

    /** Complete the fenced attempt within the same transaction as the published data. */
    public void complete(Ticket ticket) {
        if (db.update("""
                UPDATE document_jobs SET state='DONE',stage='PUBLISHED',progress=100,owner_token=NULL,
                    lease_until=NULL,failure=NULL WHERE document_id=? AND owner_token=? AND state='RUNNING'
                """,ticket.id(),ticket.token()) != 1) throw new Revoked();
    }

    /** Pick the highest priority ready item. The conditional update resolves races between nodes. */
    public Optional<Long> next() {
        return db.queryForList("SELECT document_id FROM document_jobs WHERE " + DUE
                + " ORDER BY priority DESC,available_at,document_id LIMIT 1",Long.class).stream().findFirst();
    }

    /** Acquire or reclaim an expired attempt using a database compare-and-set. */
    @Transactional
    public Ticket claim(long id) {
        String token = UUID.randomUUID().toString();
        // A lease that expires while RUNNING means that the process died. Tika outages end in QUEUED instead.
        int n = db.update("""
                UPDATE document_jobs SET crashes=CASE WHEN state='RUNNING' THEN crashes+1 ELSE crashes END,
                    state='RUNNING',owner_token=?,lease_until=?,attempts=attempts+1,
                    stage='VALIDATING',progress=1,failure=NULL WHERE document_id=? AND
                """ + DUE, token,now().plusSeconds(LEASE_SECONDS),id);
        if (n == 0) return null;
        Ticket ticket = new Ticket(id,token,
                db.queryForObject("SELECT attempts FROM document_jobs WHERE document_id=?", Integer.class,id),
                db.queryForObject("SELECT kind FROM document_jobs WHERE document_id=?",String.class,id));
        if (db.queryForObject("SELECT crashes FROM document_jobs WHERE document_id=?", Integer.class,id) < MAX_CRASHES) return ticket;
        failure(ticket,"پردازش این سند چند بار نیمه‌کاره قطع شد و متوقف ماند. فایل را بررسی کنید و سپس ادامه دهید.",0);
        return null;
    }

    /** Maintain ownership during slow blocking calls. */
    public void renew(Ticket ticket) {
        db.update("UPDATE document_jobs SET lease_until=? WHERE document_id=? AND owner_token=?",
                now().plusSeconds(LEASE_SECONDS),ticket.id(),ticket.token());
    }

    /** Release a paused worker after its current blocking call finishes. */
    public void release(Ticket ticket) {
        db.update("""
                UPDATE document_jobs SET owner_token=NULL,lease_until=NULL
                WHERE document_id=? AND owner_token=? AND state IN ('PAUSED','QUEUED')
                """,ticket.id(),ticket.token());
    }

    /** Updating this row also fences a batch or final swap within the caller's transaction. */
    public void progress(Ticket ticket, String stage, int percent) {
        if (db.update("""
                UPDATE document_jobs SET stage=?,progress=? WHERE document_id=? AND owner_token=? AND state='RUNNING'
                """,stage,percent,ticket.id(),ticket.token()) != 1) throw new Revoked();
    }

    /** Keep an existing index searchable while a replacement is paused or waiting for retry. */
    @Transactional
    public void failure(Ticket ticket, String message, int delaySeconds) {
        lockDocument(ticket.id());
        boolean retry = delaySeconds > 0;
        if (db.update("""
                UPDATE document_jobs SET state=?,available_at=?,owner_token=NULL,lease_until=NULL,failure=?
                WHERE document_id=? AND owner_token=? AND state='RUNNING'
                """,retry ? "QUEUED" : "FAILED",now().plusSeconds(delaySeconds),message,ticket.id(),ticket.token()) == 1) {
            db.update("UPDATE knowledge_documents SET status=?,error_message=? WHERE id=? AND status<>'INDEXED'",
                    retry ? "QUEUED" : "FAILED",message,ticket.id());
        }
    }

    /** Allow only valid administrative transitions. A pause is cooperative at batch boundaries. */
    @Transactional
    public boolean control(long id, String action) {
        lockDocument(id);
        return switch (action) {
            case "pause" -> db.update("""
                    UPDATE document_jobs SET state='PAUSED' WHERE document_id=? AND state IN ('RUNNING','QUEUED')
                    """,id) == 1;
            case "resume" -> db.update("""
                    UPDATE document_jobs SET state='QUEUED',available_at=CURRENT_TIMESTAMP,attempts=0,crashes=0,failure=NULL
                    WHERE document_id=? AND state IN ('PAUSED','FAILED')
                    """,id) == 1;
            case "high", "normal", "low" -> db.update("""
                    UPDATE document_jobs SET priority=? WHERE document_id=? AND state<>'DONE'
                    """, action.equals("high") ? 2 : action.equals("normal") ? 1 : 0,id) == 1;
            default -> false;
        };
    }

    /** Query only rows that passed document authorization. */
    public Map<Long,View> views(Collection<Long> ids) {
        Map<Long,View> rows = new HashMap<>();
        if (ids.isEmpty()) return rows;
        String params = String.join(",",Collections.nCopies(ids.size(),"?"));
        db.query("SELECT * FROM document_jobs WHERE document_id IN (" + params + ")", rs -> {
            rows.put(rs.getLong("document_id"), new View(rs.getString("state"),rs.getString("stage"),
                    rs.getInt("priority"),rs.getInt("progress"),rs.getInt("attempts"),
                    rs.getString("failure"),rs.getTimestamp("available_at").toLocalDateTime()));
        },ids.toArray());
        return rows;
    }
}
