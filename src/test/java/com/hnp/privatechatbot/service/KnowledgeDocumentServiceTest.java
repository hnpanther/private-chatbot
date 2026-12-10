package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.entity.Department;
import com.hnp.privatechatbot.entity.KnowledgeDocument;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.repository.ChatBotRepository;
import com.hnp.privatechatbot.repository.KnowledgeDocumentRepository;
import com.hnp.privatechatbot.service.tika.TikaClient;
import com.hnp.privatechatbot.service.tika.TikaReading;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link DocumentStorageService} (local {@code data/} storage &amp; path traversal protection)
 * and {@link KnowledgeDocumentService} (direct UTF-8 indexing, PDF OCR fallback, per-chatbot RAG scoping,
 * and complete vector + disk deletion).
 */
@ExtendWith(MockitoExtension.class)
class KnowledgeDocumentServiceTest {

    @TempDir
    Path tempDataDir;

    @Mock KnowledgeDocumentRepository documentRepository;
    @Mock ChatBotRepository chatBotRepository;
    @Mock TikaClient tikaClient;
    @Mock VectorStore vectorStore;

    private DocumentStorageService storageService;
    private KnowledgeDocumentService knowledgeService;
    private ChatBot hrBot;
    private User adminUser;

    @BeforeEach
    void setUp() throws Exception {
        storageService = new DocumentStorageService(tempDataDir.toString());
        storageService.initStorageDirectory();

        knowledgeService = new KnowledgeDocumentService(
                documentRepository, chatBotRepository, storageService, tikaClient, vectorStore);
        knowledgeService.setAsyncSubmissionEnabled(false);

        Department hr = new Department();
        hr.setId(1L);
        hr.setName("HR");

        hrBot = new ChatBot();
        hrBot.setId(7L);
        hrBot.setName("HR Assistant");
        hrBot.setDepartment(hr);
        hrBot.setRagFilterKey("hr");

        adminUser = new User();
        adminUser.setId(1L);
        adminUser.setUsername("admin");
        adminUser.setDepartments(Set.of(hr));
    }

    @Test
    void storageService_preventsPathTraversalAndStoresAndDeletesCleanly() throws Exception {
        assertThatThrownBy(() -> storageService.resolveInsideRoot(Path.of("..", "outside.txt")))
                .isInstanceOf(IllegalArgumentException.class);

        byte[] data = "سلام دنیا".getBytes(StandardCharsets.UTF_8);
        DocumentStorageService.StoredFile stored = storageService.store(
                "../../آیین‌نامه مرخصی.txt", new ByteArrayInputStream(data));

        assertThat(stored.originalFilename()).isEqualTo("آیین‌نامه مرخصی.txt");
        assertThat(storageService.exists(stored.storedRelativePath())).isTrue();
        assertThat(stored.sha256Hex()).hasSize(64);

        storageService.deleteQuietly(stored.storedRelativePath());
        assertThat(storageService.exists(stored.storedRelativePath())).isFalse();
    }

    @Test
    void uploadAndProcessUtf8Markdown_indexesScopedChunksWithoutRequiringTika() throws Exception {
        AtomicReference<KnowledgeDocument> persistedRef = new AtomicReference<>();
        when(chatBotRepository.findAllById(any())).thenReturn(List.of(hrBot));
        when(documentRepository.save(any(KnowledgeDocument.class))).thenAnswer(inv -> {
            KnowledgeDocument d = inv.getArgument(0);
            if (d.getId() == null) d.setId(42L);
            persistedRef.set(d);
            return d;
        });
        when(documentRepository.findById(42L)).thenAnswer(inv -> Optional.ofNullable(persistedRef.get()));

        MockMultipartFile mdFile = new MockMultipartFile(
                "files", "policy.md", "text/markdown",
                "# آیین‌نامه مرخصی\nهر کارمند سالانه ۲۶ روز مرخصی استحقاقی دارد.".getBytes(StandardCharsets.UTF_8));

        List<KnowledgeDocument> uploaded = knowledgeService.uploadDocuments(
                new MultipartFile[]{mdFile}, false, List.of(7L), adminUser, true);

        assertThat(uploaded).hasSize(1);
        assertThat(storageService.exists(uploaded.getFirst().getStoredPath())).isTrue();

        // Execute ingestion synchronously
        knowledgeService.processDocumentNow(42L);

        verifyNoInteractions(tikaClient);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Document>> docsCaptor = ArgumentCaptor.forClass(List.class);
        verify(vectorStore).add(docsCaptor.capture());

        List<Document> embedded = docsCaptor.getValue();
        assertThat(embedded).isNotEmpty();
        Document chunk = embedded.getFirst();
        assertThat(chunk.getMetadata())
                .containsEntry("document_id", 42L)
                .containsEntry("source", "policy.md")
                .containsEntry("document_scope", "SCOPED")
                .containsEntry("assigned_chatbot_ids", "7")
                .containsEntry("chatbot_id", "hr");

        assertThat(persistedRef.get().getStatus()).isEqualTo(KnowledgeDocument.Status.INDEXED);
        assertThat(persistedRef.get().getChunkCount()).isEqualTo(embedded.size());

        // Now delete the document and verify both vector chunks and disk file are removed
        String storedPath = persistedRef.get().getStoredPath();
        knowledgeService.deleteDocument(42L, adminUser, true);

        verify(vectorStore).delete(anyList());
        assertThat(storageService.exists(storedPath)).isFalse();
        verify(documentRepository).delete(any(KnowledgeDocument.class));
    }

    @Test
    void processPdfWithEmptyTextLayer_automaticallyEscalatesToOcrLane() throws Exception {
        AtomicReference<KnowledgeDocument> persistedRef = new AtomicReference<>();
        when(documentRepository.save(any(KnowledgeDocument.class))).thenAnswer(inv -> {
            KnowledgeDocument d = inv.getArgument(0);
            if (d.getId() == null) d.setId(99L);
            persistedRef.set(d);
            return d;
        });
        when(documentRepository.findById(99L)).thenAnswer(inv -> Optional.ofNullable(persistedRef.get()));

        MockMultipartFile scannedPdf = new MockMultipartFile(
                "files", "scanned-contract.pdf", "application/pdf", "%PDF-1.4 image-only".getBytes(StandardCharsets.UTF_8));

        knowledgeService.uploadDocuments(new MultipartFile[]{scannedPdf}, true, List.of(), adminUser, true);

        // Lane.TEXT returns 0 extracted text characters (image-only scanned PDF)
        TikaReading emptyTextReading = new TikaReading("application/pdf", 1, 0, List.of(), false, 0L);
        // Lane.OCR returns Persian OCR text
        TikaReading ocrReading = new TikaReading(
                "application/pdf", 1, 1,
                List.of(new TikaReading.Unit(1, TikaReading.Kind.PAGE, null, "", "متن قرارداد اسکن‌شده فارسی")),
                false, 26L);

        when(tikaClient.read(eq(TikaClient.Lane.TEXT), isNull(), any(), anyLong(), anyString(), eq("pdf"), anyLong()))
                .thenReturn(emptyTextReading);
        when(tikaClient.read(eq(TikaClient.Lane.OCR), eq("every-page"), any(), anyLong(), anyString(), eq("pdf"), anyLong()))
                .thenReturn(ocrReading);

        knowledgeService.processDocumentNow(99L);

        verify(tikaClient).read(eq(TikaClient.Lane.OCR), eq("every-page"), any(), anyLong(), anyString(), eq("pdf"), anyLong());
        assertThat(persistedRef.get().getStatus()).isEqualTo(KnowledgeDocument.Status.INDEXED);
        assertThat(persistedRef.get().isOcrUsed()).isTrue();
    }

    @Test
    void whenTikaIsOffline_documentRemainsQueuedAndIndexesAutomaticallyWhenTikaRecovers() throws Exception {
        AtomicReference<KnowledgeDocument> persistedRef = new AtomicReference<>();
        when(documentRepository.save(any(KnowledgeDocument.class))).thenAnswer(inv -> {
            KnowledgeDocument d = inv.getArgument(0);
            if (d.getId() == null) d.setId(77L);
            persistedRef.set(d);
            return d;
        });
        when(documentRepository.findById(77L)).thenAnswer(inv -> Optional.ofNullable(persistedRef.get()));

        MockMultipartFile wordDoc = new MockMultipartFile(
                "files", "sop.docx",
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                "PK-mock-docx-bytes".getBytes(StandardCharsets.UTF_8));

        knowledgeService.uploadDocuments(new MultipartFile[]{wordDoc}, true, List.of(), adminUser, true);
        when(documentRepository.findByStatusInOrderByCreatedAtAsc(any()))
                .thenAnswer(inv -> persistedRef.get().getStatus() == KnowledgeDocument.Status.QUEUED
                        ? List.of(persistedRef.get())
                        : List.of());

        // Attempt 1: Tika container is unreachable -> must stay QUEUED (never FAILED)
        TikaReading recoveredReading = new TikaReading(
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                1, 0,
                List.of(new TikaReading.Unit(0, TikaReading.Kind.WHOLE, null, "دستورالعمل استاندارد فناوری اطلاعات", "")),
                false, 35L);

        when(tikaClient.read(eq(TikaClient.Lane.TEXT), isNull(), any(), anyLong(), any(), eq("docx"), anyLong()))
                .thenThrow(new TikaClient.Unavailable("Connection refused", null))
                .thenReturn(recoveredReading);

        knowledgeService.drainQueuedDocumentsSequentially();

        assertThat(persistedRef.get().getStatus()).isEqualTo(KnowledgeDocument.Status.QUEUED);
        assertThat(persistedRef.get().getErrorMessage()).contains("Apache Tika");
        verifyNoInteractions(vectorStore);

        // Attempt 2: Tika comes back online -> queued document automatically drains and indexes
        knowledgeService.drainQueuedDocumentsSequentially();

        assertThat(persistedRef.get().getStatus()).isEqualTo(KnowledgeDocument.Status.INDEXED);
        assertThat(persistedRef.get().getErrorMessage()).isNull();
        verify(vectorStore).add(anyList());
    }
}
