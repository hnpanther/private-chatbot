package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.entity.KnowledgeDocument;
import com.hnp.privatechatbot.repository.DocumentJobRepository;
import com.hnp.privatechatbot.repository.KnowledgeDocumentRepository;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.*;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Exercise the migrated schema and transactional queue against an isolated H2 database. */
@SpringBootTest
@Transactional
class DocumentJobTest {
    @Autowired DocumentJobRepository jobs;
    @Autowired KnowledgeDocumentRepository documents;
    @Autowired DocumentIndexService index;
    @Autowired DocumentCatalogService catalog;
    @Autowired JdbcTemplate db;
    @Autowired TransactionTemplate tx;

    private KnowledgeDocument candidate(String hash) {
        KnowledgeDocument doc = new KnowledgeDocument();
        doc.setSha256(hash);
        doc.setGlobalScope(true);
        doc.setStoredPath("documents/test/" + hash);
        doc.setOriginalFilename("sample.txt");
        return doc;
    }

    private long register(String hash) {
        var doc = candidate(hash);
        assertThat(index.register(doc)).isTrue();
        return doc.getId();
    }

    @Test
    void catalogRebuildHasLowerPriorityAndNeverReplacesActiveJobs() {
        long id = register("catalog");
        var initial = jobs.claim(id);
        db.update("UPDATE knowledge_documents SET status='INDEXED' WHERE id=?",id);
        assertThat(jobs.queueCatalog(id,true)).isFalse();
        jobs.complete(initial);
        assertThat(jobs.queueCatalog(id,true)).isTrue();
        long other = register("native");
        assertThat(jobs.next()).contains(other);
        var refresh = jobs.claim(id);
        assertThat(refresh.kind()).isEqualTo("ENRICH");
        jobs.complete(refresh);
        assertThat(jobs.views(List.of(id)).get(id).progress()).isEqualTo(100);
    }

    @Test
    void priorityDeduplicationPauseAndRecovery() {
        long first = register("first");
        assertThat(index.register(candidate("first"))).isFalse();
        long second = register("second");
        assertThat(jobs.control(second,"high")).isTrue();
        assertThat(jobs.next()).contains(second);
        var owner = jobs.claim(second);
        assertThat(owner).isNotNull();
        assertThat(jobs.claim(second)).isNull();
        assertThat(jobs.control(second,"pause")).isTrue();
        assertThat(jobs.next()).contains(first);
        assertThatExceptionOfType(DocumentJobRepository.Revoked.class)
                .isThrownBy(() -> jobs.progress(owner,"PUBLISHING",99));
        assertThat(jobs.control(second,"resume")).isTrue();
        assertThat(jobs.claim(second)).isNull();
        jobs.release(owner);
        var resumed = jobs.claim(second);
        assertThat(resumed).isNotNull();
        jobs.renew(resumed);
        db.update("UPDATE document_jobs SET lease_until=TIMESTAMP '2000-01-01 00:00:00' WHERE document_id=?",second);
        var reclaimed = jobs.claim(second);
        assertThat(reclaimed.attempt()).isEqualTo(2);
        jobs.failure(resumed,"stale",0);
        jobs.progress(reclaimed,"OCR",18);
        assertThat(jobs.views(List.of(second)).get(second).progress()).isEqualTo(18);
        jobs.failure(reclaimed,"retry",60);
        assertThat(jobs.claim(second)).isNull();
        assertThat(jobs.views(List.of(second)).get(second).failure()).isEqualTo("retry");
    }

    @Test
    void failedReplacementKeepsSearchableDocumentAndExplicitResetClearsCheckpoints() {
        long id = register("live");
        db.update("UPDATE knowledge_documents SET status='INDEXED' WHERE id=?",id);
        var ticket = jobs.claim(id);
        jobs.failure(ticket,"failed",0);
        assertThat(db.queryForObject("SELECT status FROM knowledge_documents WHERE id=?",String.class,id)).isEqualTo("INDEXED");
        assertThat(jobs.views(List.of(id)).get(id).state()).isEqualTo("FAILED");
        assertThat(jobs.control(id,"resume")).isTrue();
        assertThat(jobs.control(id,"bogus")).isFalse();
        assertThat(jobs.claim(id)).isNotNull();
    }

    @Test
    @SuppressWarnings("unchecked")
    void resumeOnlyEmbedsMissingOrChangedBatches() {
        long id = register("partial");
        var model = mock(EmbeddingModel.class);
        ObjectProvider<EmbeddingModel> models = mock(ObjectProvider.class);
        when(models.getObject()).thenReturn(model);
        var store = new PgVectorJdbcChunkStore(db);
        store.setExpectedDimensions(2);
        var service = new DocumentIndexService(jobs,db,tx,models,store,documents,catalog);
        List<Document> chunks = new ArrayList<>();
        for (int i=0; i<33; i++) chunks.add(new Document("row " + i));
        when(model.embed(anyList())).thenReturn(Collections.nCopies(32,new float[]{1,2}))
                .thenThrow(new IllegalStateException("unavailable"))
                .thenReturn(List.of(new float[]{2,1}));
        var ticket = jobs.claim(id);
        assertThatThrownBy(() -> service.stage(ticket,chunks)).hasMessage("unavailable");
        assertThat(db.queryForObject("SELECT count(*) FROM document_job_chunks WHERE document_id=?",Integer.class,id)).isEqualTo(32);
        jobs.failure(ticket,"retry",0);
        jobs.control(id,"resume");
        var next = jobs.claim(id);
        service.stage(next,chunks);
        service.stage(next,chunks);
        verify(model,times(3)).embed(anyList());
        chunks.set(32,new Document("different"));
        service.stage(next,chunks);
        verify(model,times(4)).embed(anyList());
        assertThat(jobs.queueCatalog(id,true)).isFalse();
        jobs.failure(next,"failed",0);
        jobs.reset(id);
        assertThat(db.queryForObject("SELECT count(*) FROM document_job_chunks WHERE document_id=?",Integer.class,id)).isZero();
    }
}
