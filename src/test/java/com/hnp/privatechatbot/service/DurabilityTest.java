package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.entity.*;
import com.hnp.privatechatbot.repository.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.*;

/** Data that must survive a failure: files of a rolled back deletion, crashed jobs, and refused uploads. */
@SpringBootTest
class DurabilityTest {

    @Autowired DocumentStorageService storage;
    @Autowired TransactionTemplate transaction;
    @Autowired KnowledgeDocumentRepository documents;
    @Autowired DocumentJobRepository jobs;
    @Autowired JdbcTemplate db;
    @Autowired AttachmentRetentionService retention;
    @Autowired ChatAttachmentRepository attachments;
    @Autowired UserRepository users;
    @Autowired ChatBotRepository bots;
    @Autowired DepartmentRepository departments;

    @Test
    void aFileIsRemovedOnlyAfterTheCommit() throws Exception {
        String path = storage.store("keep.txt", new ByteArrayInputStream("متن".getBytes(StandardCharsets.UTF_8))).storedRelativePath();
        transaction.executeWithoutResult(status -> {
            storage.deleteAfterCommit(path);
            status.setRollbackOnly();
        });
        assertThat(storage.exists(path)).isTrue();
        transaction.executeWithoutResult(status -> {
            storage.deleteAfterCommit(path);
            assertThat(storage.exists(path)).isTrue();
        });
        assertThat(storage.exists(path)).isFalse();
    }

    /** An outage of Tika ends in QUEUED and may repeat without limit. Only a process that dies counts. */
    @Test
    void aDocumentThatStopsTheServerIsGivenUpAndCanBeResumed() {
        KnowledgeDocument doc = new KnowledgeDocument();
        doc.setOriginalFilename("crash.pdf");
        doc.setStoredPath("documents/none/crash.pdf");
        long id = documents.save(doc).getId();
        jobs.reset(id);
        for (int i = 0; i < 6; i++) {
            var outage = jobs.claim(id);
            jobs.failure(outage, "Tika", 1);
            db.update("UPDATE document_jobs SET available_at = ? WHERE document_id = ?", LocalDateTime.now().minusMinutes(5), id);
        }
        int started = 0;
        while (jobs.claim(id) != null) {
            started++;
            db.update("UPDATE document_jobs SET lease_until = ? WHERE document_id = ?", LocalDateTime.now().minusMinutes(5), id);
        }
        assertThat(started).isEqualTo(3);
        assertThat(jobs.views(List.of(id)).get(id).state()).isEqualTo("FAILED");
        assertThat(jobs.control(id, "resume")).isTrue();
        assertThat(jobs.claim(id)).isNotNull();
        documents.deleteById(id);
    }

    @Test
    void abandonedDraftsAreRemovedAndSentOrRecentFilesStay() {
        Department unit = new Department();
        unit.setName("پیش‌نویس " + UUID.randomUUID());
        unit = departments.save(unit);
        ChatBot bot = new ChatBot();
        bot.setName("ربات پیش‌نویس");
        bot.setDepartment(unit);
        bot = bots.save(bot);
        User owner = new User();
        owner.setUsername("draft-" + UUID.randomUUID().toString().substring(0, 8));
        owner.setPassword("x");
        owner.setFullName("مالک");
        owner = users.save(owner);
        for (String id : List.of("draft-old", "draft-new")) {
            ChatAttachment row = new ChatAttachment();
            row.setId(id);
            row.setOwner(owner);
            row.setChatBot(bot);
            row.setDraftKey(UUID.randomUUID().toString());
            row.setDisplayName(id + ".txt");
            row.setStorageKey("chat-attachments/none/" + id + ".txt");
            row.setFormat(AttachmentFormat.TXT);
            row.setSizeBytes(1L);
            row.setSha256("0");
            row.setState(AttachmentState.READY);
            row.setCreatedAt(id.equals("draft-old") ? LocalDateTime.now().minusDays(2) : LocalDateTime.now());
            row.setUpdatedAt(LocalDateTime.now());
            attachments.save(row);
        }
        retention.purgeAbandonedDrafts();
        assertThat(attachments.existsById("draft-old")).isFalse();
        assertThat(attachments.existsById("draft-new")).isTrue();
        attachments.deleteById("draft-new");
    }

    @Test
    void vectorsThatPgVectorCannotStoreAreRefused() {
        PgVectorJdbcChunkStore store = new PgVectorJdbcChunkStore(null);
        store.setExpectedDimensions(3);
        assertThatCode(() -> store.validateEmbedding(List.of(0.0, 0.5, 0.0), 0)).doesNotThrowAnyException();
        for (List<Double> bad : List.of(List.of(0.0, 0.0, 0.0), List.of(1e300, 0.0, 0.0), List.of(1e-300, 0.0, 0.0),
                new ArrayList<>(Collections.nCopies(3, Double.NaN)))) {
            assertThatThrownBy(() -> store.validateEmbedding(bad, 0)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void encryptedPdfAndOversizedArchiveAreRecognizedByTheirContent() throws Exception {
        String pdf = "%PDF-1.7\n" + "x".repeat(900_000) + "\ntrailer << /Root 1 0 R ";
        assertThat(ChatFileInspector.inspect("a.pdf", bytes(pdf + ">>"))).isEqualTo(AttachmentFormat.PDF);
        assertThatThrownBy(() -> ChatFileInspector.inspect("a.pdf", bytes(pdf + "/Encrypt 9 0 R >>")))
                .isInstanceOf(IllegalArgumentException.class);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            zip.putNextEntry(new ZipEntry("[Content_Types].xml"));
            zip.write("<Override PartName=\"/word/document.xml\"/>".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry("word/document.xml"));
            byte[] block = new byte[1_000_000];
            for (int i = 0; i < 110; i++) zip.write(block);
            zip.closeEntry();
        }
        assertThat(out.size()).isLessThan(1_000_000);
        assertThatThrownBy(() -> ChatFileInspector.inspect("a.docx", new ByteArrayInputStream(out.toByteArray())))
                .hasMessageContaining("بازشده");
    }

    private static ByteArrayInputStream bytes(String text) {
        return new ByteArrayInputStream(text.getBytes(StandardCharsets.ISO_8859_1));
    }
}
