package com.hnp.privatechatbot.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hnp.privatechatbot.entity.KnowledgeDocument;
import com.hnp.privatechatbot.repository.DocumentJobRepository;
import com.hnp.privatechatbot.repository.DocumentJobRepository.Ticket;
import com.hnp.privatechatbot.repository.KnowledgeDocumentRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/** Persists completed batches outside the search index and publishes a complete generation atomically. */
@Service
@RequiredArgsConstructor
public class DocumentIndexService {
    private static final int BATCH_SIZE = 32;
    private static final ObjectMapper JSON = new ObjectMapper();
    private final DocumentJobRepository jobs;
    private final JdbcTemplate db;
    private final TransactionTemplate transactions;
    private final ObjectProvider<EmbeddingModel> models;
    private final PgVectorJdbcChunkStore vectors;
    private final KnowledgeDocumentRepository documents;
    private final DocumentCatalogService catalog;

    @Value("${app.embedding.provider:}/${spring.ai.openai.embedding.model:}/${app.embedding.base-url:}/${app.jobs.embedding-revision:1}")
    private String profile;

    /** Register each immutable blob and its work item together, deduplicating only within identical scopes. */
    public boolean register(KnowledgeDocument candidate) {
        return Boolean.TRUE.equals(transactions.execute(tx -> {
            jobs.lockRegistration();
            var matches = documents.findBySha256AndGlobalScope(candidate.getSha256(),candidate.isGlobalScope());
            var target = botIds(candidate);
            for (var existing : matches) {
                if (!existing.getStoredPath().startsWith("external://")
                        && (candidate.isGlobalScope() || botIds(existing).equals(target))) return false;
            }
            documents.saveAndFlush(candidate);
            jobs.reset(candidate.getId());
            return true;
        }));
    }

    /** Compare persistent IDs rather than managed entity instances. */
    private static Set<Long> botIds(KnowledgeDocument doc) {
        Set<Long> ids = new HashSet<>();
        doc.getAssignedChatBots().forEach(bot -> ids.add(bot.getId()));
        return ids;
    }

    /** Invalidate checkpoints when text, scope, model or dimensions change. */
    private String fingerprint(Document doc) {
        try {
            String input = profile + ":" + vectors.getExpectedDimensions() + ":" + JSON.valueToTree(doc.getMetadata())
                    + "\n" + doc.getText();
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Reuse only matching batches. No database transaction spans a remote embedding call. */
    public void stage(Ticket ticket, List<Document> chunks) {
        Map<Integer,String> existing = new HashMap<>();
        db.query("SELECT ordinal,fingerprint FROM document_job_chunks WHERE document_id=?", rs -> {
            existing.put(rs.getInt(1),rs.getString(2));
        },ticket.id());
        for (int start = 0; start < chunks.size(); start += BATCH_SIZE) {
            int offset = start;
            int end = Math.min(chunks.size(),start+BATCH_SIZE);
            var batch = chunks.subList(start,end);
            jobs.progress(ticket,"EMBEDDING",30 + 65 * start / chunks.size());
            var hashes = batch.stream().map(this::fingerprint).toList();
            boolean complete = true;
            for (int i = 0; i < batch.size(); i++) {
                if (!hashes.get(i).equals(existing.get(start+i))) complete = false;
            }
            if (complete) continue;
            List<float[]> output = models.getObject().embed(batch.stream().map(Document::getText).toList());
            if (output.size()!=batch.size()) throw new IllegalStateException("Incomplete embedding batch");
            for (float[] values : output) {
                if (values.length!=vectors.getExpectedDimensions()) throw new IllegalArgumentException("Invalid embedding dimensions");
                for (float v : values) if (!Float.isFinite(v)) throw new IllegalArgumentException("Invalid embedding value");
            }
            transactions.executeWithoutResult(tx -> {
                jobs.progress(ticket,"EMBEDDING",30 + 65 * end / chunks.size());
                db.update("DELETE FROM document_job_chunks WHERE document_id=? AND ordinal>=? AND ordinal<?",
                        ticket.id(),offset,end);
                db.batchUpdate("""
                        INSERT INTO document_job_chunks(document_id,ordinal,chunk_id,fingerprint,content,metadata,embedding)
                        VALUES (?,?,?,?,?,?,?)
                        """, new org.springframework.jdbc.core.BatchPreparedStatementSetter() {
                    public int getBatchSize() { return batch.size(); }
                    public void setValues(java.sql.PreparedStatement ps,int i) throws java.sql.SQLException {
                        Document doc = batch.get(i);
                        ps.setLong(1,ticket.id());
                        ps.setInt(2,offset+i);
                        ps.setString(3,doc.getId());
                        ps.setString(4,hashes.get(i));
                        ps.setString(5,doc.getText());
                        ps.setString(6,JSON.valueToTree(doc.getMetadata()).toString());
                        ps.setString(7,Arrays.toString(output.get(i)));
                    }
                });
            });
        }
    }

    /** Roll back deletion, insertion, document statistics and catalog together on any failure. */
    public void publish(Ticket ticket, KnowledgeDocument current, List<Document> chunks) {
        jobs.progress(ticket,"VALIDATING_INDEX",96);
        transactions.executeWithoutResult(tx -> {
            jobs.lockDocument(ticket.id());
            jobs.progress(ticket,"PUBLISHING",99);
            db.update("DELETE FROM vector_store WHERE metadata->>'document_id'=?",Long.toString(ticket.id()));
            int inserted = db.update("""
                    INSERT INTO vector_store(id,content,metadata,embedding)
                    SELECT chunk_id::uuid,content,metadata::json,embedding::vector FROM document_job_chunks
                    WHERE document_id=? AND ordinal>=0 AND ordinal<?
                    """,ticket.id(),chunks.size());
            if (inserted != chunks.size() || inserted == 0) throw new IllegalStateException("Incomplete staged index");
            documents.saveAndFlush(current);
            catalog.indexed(current,chunks);
            db.update("DELETE FROM document_job_chunks WHERE document_id=?",ticket.id());
            jobs.complete(ticket);
        });
    }

    /** Mark live chunks as valid, superseded or draft. The scope stays unchanged, so a restored document needs no re-indexing. */
    public void changeValidity(KnowledgeDocument doc, Map<String,Object> validity) {
        if (doc.getChunkCount() > 0) {
            db.update("""
                    UPDATE vector_store SET metadata=((metadata::jsonb - 'validity' - 'superseded_revision')
                        || ?::jsonb)::json WHERE metadata->>'document_id'=?
                    """,JSON.valueToTree(validity).toString(),doc.getId().toString());
        }
        fence(doc.getId());
    }

    /** Change live scope immediately without re-embedding or leaving stale tags during outages. */
    public void changeScope(KnowledgeDocument doc, Map<String,Object> scope) {
        if (doc.getChunkCount() > 0) {
            db.update("""
                    UPDATE vector_store SET metadata=((metadata::jsonb - 'document_scope' - 'assigned_chatbot_ids'
                        - 'chatbot_id') || ?::jsonb)::json WHERE metadata->>'document_id'=?
                    """,JSON.valueToTree(scope).toString(),doc.getId().toString());
        }
        fence(doc.getId());
    }

    /** A running job read the old metadata, so it starts again before another batch can publish it. */
    private void fence(long id) {
        db.update("""
                UPDATE document_jobs SET state=CASE WHEN state='RUNNING' THEN 'QUEUED' ELSE state END
                WHERE document_id=? AND state<>'DONE'
                """,id);
    }
}
