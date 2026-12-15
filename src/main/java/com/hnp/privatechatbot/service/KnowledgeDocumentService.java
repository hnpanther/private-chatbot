package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.entity.Department;
import com.hnp.privatechatbot.entity.KnowledgeDocument;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.repository.ChatBotRepository;
import com.hnp.privatechatbot.repository.DepartmentRepository;
import com.hnp.privatechatbot.repository.KnowledgeDocumentRepository;
import com.hnp.privatechatbot.util.DepartmentHierarchyUtil;
import com.hnp.privatechatbot.service.tika.PersianTextNormalizer;
import com.hnp.privatechatbot.service.tika.SmartTextChunker;
import com.hnp.privatechatbot.service.tika.TextQuality;
import com.hnp.privatechatbot.service.tika.TikaClient;
import com.hnp.privatechatbot.service.tika.TikaReading;
import com.hnp.privatechatbot.storage.StorageUnavailableException;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

/**
 * Orchestrates the end-to-end lifecycle of in-app RAG knowledge base documents:
 * <ol>
 *   <li>Saves uploaded files onto local disk inside {@code data/} via {@link DocumentStorageService}.</li>
 *   <li>Persists {@link KnowledgeDocument} metadata and per-chatbot RAG scoping assignments.</li>
 *   <li>Dispatches non-blocking asynchronous background extraction and embedding jobs:
 *       <ul>
 *         <li>Direct UTF-8 fast path for plain-text formats ({@code .txt}, {@code .md}, {@code .csv}, {@code .json})</li>
 *         <li>Two-lane Apache Tika 4.1 extraction ({@code tika-text:9998} and {@code tika-ocr:9999}) with
 *             {@link TextQuality} reversed-Persian repair and automatic OCR fallback on scanned/garbled PDFs</li>
 *         <li>Persian normalization ({@link PersianTextNormalizer}) and overlapping smart chunking
 *             ({@link SmartTextChunker})</li>
 *         <li>Vector embedding into pgVector ({@code vector_store}) with deterministic UUID tracking</li>
 *       </ul>
 *   </li>
 *   <li>Supports live chatbot re-assignment, manual re-indexing, and clean deletion of disk files + vector chunks.</li>
 * </ol>
 */
@Service
@Slf4j
public class KnowledgeDocumentService {

    /** Plain-text extensions read directly as UTF-8 without requiring a running Tika container. */
    private static final Set<String> DIRECT_UTF8_EXTENSIONS = Set.of(
            "txt", "md", "markdown", "csv", "tsv", "json", "jsonl", "log", "yml", "yaml"
    );

    /** Image extensions routed directly to the Tesseract OCR Tika lane. */
    private static final Set<String> IMAGE_OCR_EXTENSIONS = Set.of(
            "png", "jpg", "jpeg", "tif", "tiff", "bmp", "webp", "gif"
    );

    @Autowired
    private DocumentCatalogService catalog;

    private final KnowledgeDocumentRepository documentRepository;
    private final ChatBotRepository chatBotRepository;
    private final DocumentStorageService storageService;
    private final TikaClient tikaClient;
    private final VectorStore vectorStore;

    private DepartmentRepository departmentRepository;
    private PgVectorJdbcChunkStore jdbcChunkStore;

    @Autowired(required = false)
    public void setDepartmentRepository(DepartmentRepository departmentRepository) {
        this.departmentRepository = departmentRepository;
    }

    @Autowired(required = false)
    public void setJdbcChunkStore(PgVectorJdbcChunkStore jdbcChunkStore) {
        this.jdbcChunkStore = jdbcChunkStore;
    }

    /**
     * The one Tika worker, shared with private chat files. This service does not start a second thread.
     */
    private final TikaWorkQueue tikaQueue;

    /** Deduplicates pending delayed retry timers while waiting for Tika to become reachable. */
    private final AtomicBoolean retryTimerScheduled = new AtomicBoolean(false);

    @Value("${app.tika.enabled:true}")
    private boolean tikaEnabled = true;

    @Value("${app.tika.ocr-enabled:true}")
    private boolean tikaOcrEnabled = true;

    @Value("${app.tika.max-characters:2000000}")
    private long maxCharacters = 2_000_000L;

    @Value("${app.tika.retry-delay-seconds:15}")
    private int tikaRetryDelaySeconds = 15;

    @Value("${app.rag.chunk-size:700}")
    private int chunkSize = 700;

    @Value("${app.rag.chunk-overlap:100}")
    private int chunkOverlap = 100;

    /** Exact row counts stop here. Larger sheets still report the cap instead of stalling every other user. */
    @Value("${app.table.max-scan-rows:200000}")
    private int tableMaxScanRows = 200_000;

    /** How many data rows are embedded. The profile chunk still carries the full scanned count. */
    @Value("${app.table.index-rows:8000}")
    private int tableIndexRows = 8_000;

    /** Controls whether uploaded documents are automatically submitted to the async worker (disableable in unit tests). */
    private boolean asyncSubmissionEnabled = true;

    @Autowired
    public KnowledgeDocumentService(KnowledgeDocumentRepository documentRepository,
                                    ChatBotRepository chatBotRepository,
                                    DocumentStorageService storageService,
                                    TikaClient tikaClient,
                                    ObjectProvider<VectorStore> vectorStoreProvider,
                                    TikaWorkQueue tikaQueue) {
        this(documentRepository, chatBotRepository, storageService, tikaClient,
                vectorStoreProvider != null ? vectorStoreProvider.getIfAvailable() : null, tikaQueue);
    }

    /** Test constructor. Its queue is private to this instance and accepts no background jobs. */
    public KnowledgeDocumentService(KnowledgeDocumentRepository documentRepository,
                                    ChatBotRepository chatBotRepository,
                                    DocumentStorageService storageService,
                                    TikaClient tikaClient,
                                    VectorStore vectorStore) {
        this(documentRepository, chatBotRepository, storageService, tikaClient, vectorStore, new TikaWorkQueue());
        this.tikaQueue.setAcceptJobs(false);
    }

    public KnowledgeDocumentService(KnowledgeDocumentRepository documentRepository,
                                    ChatBotRepository chatBotRepository,
                                    DocumentStorageService storageService,
                                    TikaClient tikaClient,
                                    VectorStore vectorStore,
                                    TikaWorkQueue tikaQueue) {
        this.documentRepository = documentRepository;
        this.chatBotRepository = chatBotRepository;
        this.storageService = storageService;
        this.tikaClient = tikaClient;
        this.vectorStore = vectorStore;
        this.tikaQueue = tikaQueue;
    }

    /** Re-queues any documents left in transient states (QUEUED / EXTRACTING / EMBEDDING) across a server restart. */
    @PostConstruct
    public void resumeInterruptedIngestions() {
        try {
            List<KnowledgeDocument> unfinished = documentRepository.findByStatusInOrderByCreatedAtAsc(List.of(
                    KnowledgeDocument.Status.QUEUED,
                    KnowledgeDocument.Status.EXTRACTING,
                    KnowledgeDocument.Status.EMBEDDING
            ));
            if (!unfinished.isEmpty()) {
                for (KnowledgeDocument doc : unfinished) {
                    if (doc.getStatus() != KnowledgeDocument.Status.QUEUED) {
                        doc.setStatus(KnowledgeDocument.Status.QUEUED);
                        documentRepository.save(doc);
                    }
                }
                log.info("Resuming {} queued RAG document ingestion job(s) in sequential FIFO order", unfinished.size());
                triggerQueueDrain();
            }
        } catch (Exception e) {
            log.debug("Skipping startup ingestion resume check: {}", e.getMessage());
        }
    }

    public void setAsyncSubmissionEnabled(boolean enabled) {
        this.asyncSubmissionEnabled = enabled;
        this.tikaQueue.setAcceptJobs(enabled);
    }

    /**
     * Lists documents visible to the caller: all documents for {@code ROLE_ADMIN},
     * or department-scoped documents for {@code ROLE_DEPT_ADMIN}.
     */
    @Transactional(readOnly = true)
    public List<KnowledgeDocument> listDocumentsForUser(User actor, boolean isFullAdmin) {
        if (isFullAdmin) {
            return documentRepository.findAllByOrderByCreatedAtDesc();
        }
        Set<Department> effectiveDepts = resolveEffectiveActorDepartments(actor);
        if (effectiveDepts.isEmpty()) {
            return Collections.emptyList();
        }
        return documentRepository.findVisibleForDepartments(effectiveDepts);
    }

    /**
     * Saves one or more uploaded files onto local disk ({@code data/}), persists their database rows
     * with the chosen chatbot scope, and schedules asynchronous Tika extraction + pgVector indexing.
     */
    public List<KnowledgeDocument> uploadDocuments(MultipartFile[] files,
                                                   boolean globalScope,
                                                   Collection<Long> chatbotIds,
                                                   User uploader,
                                                   boolean isFullAdmin) throws IOException {
        if (files == null || files.length == 0) {
            throw new IllegalArgumentException("هیچ فایلی برای بارگذاری انتخاب نشده است");
        }

        // Department admins cannot create system-wide GLOBAL documents; enforce chatbot/department scope
        boolean effectiveGlobal = isFullAdmin && globalScope;
        Set<ChatBot> resolvedBots = resolveAuthorizedChatBots(chatbotIds, uploader, isFullAdmin);
        if (!effectiveGlobal && resolvedBots.isEmpty()) {
            throw new IllegalArgumentException("لطفاً حداقل یک چت‌بات مجاز را برای اختصاص سند انتخاب کنید (یا حالت عمومی را فعال نمایید)");
        }

        List<KnowledgeDocument> created = new ArrayList<>();
        for (MultipartFile file : files) {
            if (file == null || file.isEmpty()) {
                continue;
            }
            DocumentStorageService.StoredFile stored;
            try (InputStream in = file.getInputStream()) {
                stored = storageService.store(file.getOriginalFilename(), in);
            }

            KnowledgeDocument doc = new KnowledgeDocument();
            doc.setOriginalFilename(stored.originalFilename());
            doc.setStoredPath(stored.storedRelativePath());
            doc.setContentType(file.getContentType());
            doc.setFileExtension(stored.extension());
            doc.setFileSize(stored.sizeBytes());
            doc.setSha256(stored.sha256Hex());
            doc.setGlobalScope(effectiveGlobal);
            doc.setAssignedChatBots(new HashSet<>(resolvedBots));
            doc.setDepartment(determineOwningDepartment(resolvedBots, uploader));
            doc.setUploadedBy(uploader != null ? uploader.getUsername() : "admin");
            doc.setStatus(KnowledgeDocument.Status.QUEUED);

            KnowledgeDocument saved = documentRepository.save(doc);
            created.add(saved);
            enqueueAsync(saved.getId());
        }

        if (created.isEmpty()) {
            throw new IllegalArgumentException("فایل‌های انتخاب‌شده خالی بودند");
        }
        return created;
    }

    /**
     * Updates which chatbots are allowed to search this document in RAG and triggers a background
     * re-index so vector metadata reflects the updated scope.
     */
    @Transactional
    public KnowledgeDocument updateAssignments(Long documentId,
                                               boolean globalScope,
                                               Collection<Long> chatbotIds,
                                               User actor,
                                               boolean isFullAdmin) {
        KnowledgeDocument doc = loadAuthorizedDocument(documentId, actor, isFullAdmin);
        boolean effectiveGlobal = isFullAdmin && globalScope;
        Set<ChatBot> resolvedBots = resolveAuthorizedChatBots(chatbotIds, actor, isFullAdmin);
        if (!effectiveGlobal && resolvedBots.isEmpty()) {
            throw new IllegalArgumentException("لطفاً حداقل یک چت‌بات را انتخاب کنید یا حالت عمومی را فعال نمایید");
        }

        doc.setGlobalScope(effectiveGlobal);
        doc.getAssignedChatBots().clear();
        doc.getAssignedChatBots().addAll(resolvedBots);
        if (doc.getDepartment() == null && !resolvedBots.isEmpty()) {
            doc.setDepartment(resolvedBots.iterator().next().getDepartment());
        }
        doc.setStatus(KnowledgeDocument.Status.QUEUED);
        doc.setErrorMessage(null);
        KnowledgeDocument saved = documentRepository.save(doc);

        enqueueAsync(saved.getId());
        return saved;
    }

    /** Queues an existing document for fresh extraction and vector re-embedding. */
    @Transactional
    public void triggerReindex(Long documentId, User actor, boolean isFullAdmin) {
        KnowledgeDocument doc = loadAuthorizedDocument(documentId, actor, isFullAdmin);
        doc.setStatus(KnowledgeDocument.Status.QUEUED);
        doc.setErrorMessage(null);
        documentRepository.save(doc);
        enqueueAsync(doc.getId());
    }

    /**
     * Deletes a document completely: removes its vector chunks from {@code vector_store},
     * deletes the physical file from {@code data/}, and removes the database record.
     */
    @Transactional
    public void deleteDocument(Long documentId, User actor, boolean isFullAdmin) {
        KnowledgeDocument doc = loadAuthorizedDocument(documentId, actor, isFullAdmin);
        deleteExistingVectorChunks(doc);
        if (doc.getStoredPath() != null && !doc.getStoredPath().startsWith("external://")) {
            storageService.deleteQuietly(doc.getStoredPath());
        }
        documentRepository.delete(doc);
        log.info("Deleted knowledge document id={}, file='{}'", documentId, doc.getOriginalFilename());
    }

    /**
     * Detaches a chatbot from any assigned documents prior to deleting the chatbot entity.
     */
    @Transactional
    public void detachChatBotFromDocuments(ChatBot chatBot) {
        List<KnowledgeDocument> docs = documentRepository.findByAssignedChatBot(chatBot);
        for (KnowledgeDocument doc : docs) {
            doc.getAssignedChatBots().removeIf(cb -> Objects.equals(cb.getId(), chatBot.getId()));
            documentRepository.save(doc);
        }
    }

    private enum ProcessingResult {
        DONE,
        DEFERRED_TIKA_UNAVAILABLE
    }

    /**
     * Executes extraction, chunking, and vector embedding for a single document while holding
     * the shared {@link TikaWorkQueue} so at most ONE file is ever sent to Tika concurrently.
     *
     * <p>If Apache Tika is unreachable or temporarily busy (HTTP 429), the document is kept in
     * {@link KnowledgeDocument.Status#QUEUED} rather than failing, and an automatic retry is scheduled.
     */
    public void processDocumentNow(Long documentId) {
        ProcessingResult result = processDocumentSynchronized(documentId);
        if (result == ProcessingResult.DEFERRED_TIKA_UNAVAILABLE) {
            scheduleDelayedRetry();
        }
    }

    private ProcessingResult processDocumentSynchronized(Long documentId) {
        return tikaQueue.exclusive(() -> processDocumentBody(documentId));
    }

    private ProcessingResult processDocumentBody(Long documentId) {
            Optional<KnowledgeDocument> opt = documentRepository.findById(documentId);
            if (opt.isEmpty()) {
                return ProcessingResult.DONE;
            }
            KnowledgeDocument doc = opt.get();

            try {
                if (!storageService.exists(doc.getStoredPath())) {
                    markFailed(documentId, "فایل فیزیکی در پوشه data یافت نشد: " + doc.getStoredPath());
                    return ProcessingResult.DONE;
                }

                updateStatus(documentId, KnowledgeDocument.Status.EXTRACTING, null);

                // Spreadsheets are counted locally. Their profile chunk answers aggregate questions,
                // and only a bounded set of rows is embedded for lookup.
                String extension = fileExtension(doc);
                List<SmartTextChunker.TextChunk> chunks;
                ExtractionOutcome extracted;
                if (TabularTable.supports(extension)) {
                    try (InputStream in = storageService.openStream(doc.getStoredPath())) {
                        TabularTable.TableScan scan = TabularTable.scan(in, extension, tableMaxScanRows, tableIndexRows);
                        chunks = TabularTable.knowledgeChunks(scan, doc.getOriginalFilename(), chunkSize);
                    }
                    int chars = chunks.stream().mapToInt(chunk -> chunk.text().length()).sum();
                    extracted = new ExtractionOutcome(List.of(), 1, false, chars);
                } else {
                    extracted = extractDocumentUnits(doc);
                    chunks = Set.of("xls").contains(extension)
                            ? SmartTextChunker.chunkSpreadsheetRows(extracted.units(), chunkSize)
                            : SmartTextChunker.chunkUnits(extracted.units(), chunkSize, chunkOverlap);
                }

                if (chunks.isEmpty()) {
                    markFailed(documentId, "متن قابل استخراجی در این سند یافت نشد (ممکن است تصویر بدون متن یا فایل رمزگذاری‌شده باشد)");
                    return ProcessingResult.DONE;
                }

                // 2. Embed chunks into VectorStore
                updateStatus(documentId, KnowledgeDocument.Status.EMBEDDING, null);

                KnowledgeDocument current = documentRepository.findById(documentId).orElse(null);
                if (current == null) {
                    return ProcessingResult.DONE;
                }

                deleteExistingVectorChunks(current);

                if (vectorStore == null) {
                    markFailed(documentId, "سرویس پایگاه داده برداری (pgVector / VectorStore) در دسترس نیست");
                    return ProcessingResult.DONE;
                }

                List<String> chunkIds = new ArrayList<>(chunks.size());
                List<Document> vectorDocs = new ArrayList<>(chunks.size());
                Map<String, Object> scopeMeta = buildScopeMetadata(current);

                for (SmartTextChunker.TextChunk chunk : chunks) {
                    String uuid = UUID.nameUUIDFromBytes(
                            (current.getId() + ":" + current.getSha256() + ":" + chunk.index())
                                    .getBytes(StandardCharsets.UTF_8)
                    ).toString();

                    Map<String, Object> metadata = new LinkedHashMap<>(scopeMeta);
                    metadata.put("document_id", current.getId());
                    metadata.put("source", current.getOriginalFilename());
                    metadata.put("chunk_index", chunk.index());
                    if (chunk.unitNumber() > 0) {
                        metadata.put("page", chunk.unitNumber());
                    }
                    if (chunk.unitLabel() != null && !chunk.unitLabel().isBlank()) {
                        metadata.put("unit_label", chunk.unitLabel());
                    }

                    // Correct corroborated visual-order headers before generating new vectors.
                    String text = CatalogExtractor.repairHeader(current.getOriginalFilename(), chunk.text());
                    vectorDocs.add(new Document(uuid, text, metadata));
                    chunkIds.add(uuid);
                }

                int batchSize = 32;
                for (int i = 0; i < vectorDocs.size(); i += batchSize) {
                    List<Document> batch = vectorDocs.subList(i, Math.min(i + batchSize, vectorDocs.size()));
                    vectorStore.add(batch);
                }

                current.setStatus(KnowledgeDocument.Status.INDEXED);
                current.setChunkCount(vectorDocs.size());
                current.setPageCount(extracted.pageCount());
                current.setOcrUsed(extracted.ocrUsed());
                current.setExtractedChars(extracted.totalChars());
                current.setVectorChunkIds(String.join(",", chunkIds));
                current.setErrorMessage(null);
                current.setIndexedAt(LocalDateTime.now());
                documentRepository.save(current);
                if (catalog != null) {
                    try {
                        catalog.indexed(current, vectorDocs);
                    } catch (RuntimeException e) {
                        log.warn("Catalog refresh deferred for document id={}", current.getId(), e);
                    }
                }

                log.info("Indexed knowledge document id={}, file='{}', chunks={}, pages={}, ocr={}",
                        current.getId(), current.getOriginalFilename(),
                        vectorDocs.size(), extracted.pageCount(), extracted.ocrUsed());
                return ProcessingResult.DONE;
            } catch (TikaClient.Unavailable e) {
                log.warn("Tika unavailable for document id={} — keeping in QUEUED state for automatic retry: {}",
                        documentId, e.getMessage());
                updateStatus(documentId, KnowledgeDocument.Status.QUEUED,
                        "در صف انتظار اتصال به سرویس Apache Tika (به محض در دسترس قرار گرفتن Tika به نوبت پردازش می‌شود)");
                return ProcessingResult.DEFERRED_TIKA_UNAVAILABLE;
            } catch (TikaClient.Refused e) {
                log.warn("Tika refused document id={}: {}", documentId, e.getMessage());
                markFailed(documentId, "قالب فایل توسط Apache Tika قابل خواندن نیست: " + safeTruncate(e.getMessage(), 280));
                return ProcessingResult.DONE;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                updateStatus(documentId, KnowledgeDocument.Status.QUEUED, "پردازش متوقف شد؛ در صف تلاش مجدد");
                return ProcessingResult.DEFERRED_TIKA_UNAVAILABLE;
            } catch (StorageUnavailableException e) {
                log.warn("File store unavailable for document id={}: {}", documentId, e.getMessage());
                updateStatus(documentId, KnowledgeDocument.Status.QUEUED,
                        "در صف انتظار اتصال به فضای ذخیره‌سازی فایل");
                return ProcessingResult.DEFERRED_TIKA_UNAVAILABLE;
            } catch (UncheckedIOException e) {
                if (StorageUnavailableException.findIn(e).isPresent()) {
                    log.warn("File store unavailable for document id={}: {}", documentId, e.getMessage());
                    updateStatus(documentId, KnowledgeDocument.Status.QUEUED,
                            "در صف انتظار اتصال به فضای ذخیره‌سازی فایل");
                    return ProcessingResult.DEFERRED_TIKA_UNAVAILABLE;
                }
                log.error("Failed to index knowledge document id={}: {}", documentId, e.getMessage(), e);
                markFailed(documentId, "خطا در پردازش یا امبدینگ سند: " + safeTruncate(e.getMessage(), 320));
                return ProcessingResult.DONE;
            } catch (Exception e) {
                log.error("Failed to index knowledge document id={}: {}", documentId, e.getMessage(), e);
                markFailed(documentId, "خطا در پردازش یا امبدینگ سند: " + safeTruncate(e.getMessage(), 320));
                return ProcessingResult.DONE;
            }
    }

    // ── Internal FIFO Queue & Extraction Helpers ─────────────────────────────

    private record ExtractionOutcome(
            List<SmartTextChunker.SourceUnit> units,
            int pageCount,
            boolean ocrUsed,
            long totalChars
    ) {}

    private void enqueueAsync(Long documentId) {
        triggerQueueDrain();
    }

    /** Submits a FIFO drain pass on the single-threaded worker so queued files process strictly one at a time. */
    private void triggerQueueDrain() {
        if (!asyncSubmissionEnabled) {
            return;
        }
        tikaQueue.submit(this::drainQueuedDocumentsSequentially);
    }

    /**
     * Processes all {@code QUEUED} documents strictly one by one in FIFO ({@code createdAt ASC}) order.
     * If Tika is offline, plain-text UTF-8 files still complete immediately while Tika-dependent files
     * remain {@code QUEUED} and a retry pass is scheduled automatically after {@link #tikaRetryDelaySeconds}.
     */
    public void drainQueuedDocumentsSequentially() {
        List<KnowledgeDocument> queued = documentRepository.findByStatusInOrderByCreatedAtAsc(
                List.of(KnowledgeDocument.Status.QUEUED));
        if (queued.isEmpty()) {
            return;
        }

        boolean tikaWasUnavailable = false;
        for (KnowledgeDocument doc : queued) {
            // If Tika already proved unreachable during this pass, skip probing Tika again for every binary
            // document in the backlog and wait for the next retry tick, while still allowing direct UTF-8 files.
            if (tikaWasUnavailable && requiresTikaContainer(doc)) {
                if (doc.getErrorMessage() == null || doc.getErrorMessage().isBlank()) {
                    updateStatus(doc.getId(), KnowledgeDocument.Status.QUEUED,
                            "در صف انتظار اتصال به سرویس Apache Tika (به نوبت پردازش می‌شود)");
                }
                continue;
            }

            ProcessingResult outcome = processDocumentSynchronized(doc.getId());
            if (outcome == ProcessingResult.DEFERRED_TIKA_UNAVAILABLE) {
                tikaWasUnavailable = true;
            }
        }

        if (tikaWasUnavailable) {
            scheduleDelayedRetry();
        }
    }

    /** Use the same format for extraction and deciding worksheet row boundaries. */
    private static String fileExtension(KnowledgeDocument doc) {
        return doc.getFileExtension() != null && !doc.getFileExtension().isBlank()
                ? doc.getFileExtension().trim().toLowerCase(Locale.ROOT)
                : DocumentStorageService.extractExtension(doc.getOriginalFilename());
    }

    private boolean requiresTikaContainer(KnowledgeDocument doc) {
        String ext = fileExtension(doc);
        if (DIRECT_UTF8_EXTENSIONS.contains(ext) || TabularTable.supports(ext)) {
            return false;
        }
        return doc.getContentType() == null || !doc.getContentType().startsWith("text/");
    }

    private void scheduleDelayedRetry() {
        if (!asyncSubmissionEnabled) {
            return;
        }
        if (retryTimerScheduled.compareAndSet(false, true)) {
            int delay = Math.max(2, tikaRetryDelaySeconds);
            log.info("Scheduling automatic Tika queue retry in {} second(s)", delay);
            tikaQueue.schedule(() -> {
                retryTimerScheduled.set(false);
                drainQueuedDocumentsSequentially();
            }, delay);
        }
    }

    private ExtractionOutcome extractDocumentUnits(KnowledgeDocument doc) throws IOException, InterruptedException {
        String ext = fileExtension(doc);

        // Fast Path: Read UTF-8 plain-text formats directly from disk without requiring Tika
        if (DIRECT_UTF8_EXTENSIONS.contains(ext)
                || (doc.getContentType() != null && doc.getContentType().startsWith("text/"))) {
            String raw;
            try (InputStream in = storageService.openStream(doc.getStoredPath())) {
                byte[] bytes = in.readNBytes((int) Math.min(maxCharacters * 4, 16 * 1024 * 1024L));
                raw = new String(bytes, StandardCharsets.UTF_8);
            }
            if (!raw.isEmpty() && raw.charAt(0) == '\uFEFF') {
                raw = raw.substring(1);
            }
            String normalized = PersianTextNormalizer.normalize(raw);
            return new ExtractionOutcome(
                    List.of(new SmartTextChunker.SourceUnit(0, "", normalized)),
                    1,
                    false,
                    normalized.length()
            );
        }

        if (!tikaEnabled) {
            throw new TikaClient.Unavailable("Apache Tika integration is disabled (app.tika.enabled=false)", null);
        }

        long fileSize = storageService.size(doc.getStoredPath());

        // Image Formats -> Direct OCR Lane
        if (IMAGE_OCR_EXTENSIONS.contains(ext)
                || (doc.getContentType() != null && doc.getContentType().startsWith("image/"))) {
            if (!tikaOcrEnabled) {
                throw new TikaClient.Refused("OCR is disabled; cannot extract text from image files");
            }
            TikaReading ocrReading = tikaClient.read(
                    TikaClient.Lane.OCR, null,
                    () -> openUnchecked(doc.getStoredPath()),
                    fileSize, doc.getContentType(), ext, maxCharacters);
            return toExtractionOutcome(ocrReading, true, false);
        }

        // PDF Documents -> Fast TEXT Lane first, then TextQuality evaluation & OCR fallback if needed
        if ("pdf".equals(ext) || "application/pdf".equalsIgnoreCase(doc.getContentType())) {
            TikaReading textReading = tikaClient.read(
                    TikaClient.Lane.TEXT, null,
                    () -> openUnchecked(doc.getStoredPath()),
                    fileSize, "application/pdf", "pdf", maxCharacters);

            String combinedLayer = textReading.units().stream()
                    .map(TikaReading.Unit::layer)
                    .filter(Objects::nonNull)
                    .collect(Collectors.joining("\n"));

            TextQuality.Score quality = TextQuality.score(combinedLayer);
            log.debug("PDF text quality for doc id={}: verdict={}, words={}, normalHits={}, reversedHits={}",
                    doc.getId(), quality.verdict(), quality.words(), quality.normalHits(), quality.reversedHits());

            if (combinedLayer.isBlank() || quality.verdict() == TextQuality.Verdict.GARBAGE) {
                if (tikaOcrEnabled) {
                    String preset = quality.verdict() == TextQuality.Verdict.GARBAGE ? "ocr-only" : "every-page";
                    log.info("Escalating PDF doc id={} to Tika OCR lane (reason={}, preset={})",
                            doc.getId(), combinedLayer.isBlank() ? "EMPTY_TEXT_LAYER" : "GARBAGE_ENCODING", preset);
                    TikaReading ocrReading = tikaClient.read(
                            TikaClient.Lane.OCR, preset,
                            () -> openUnchecked(doc.getStoredPath()),
                            fileSize, "application/pdf", "pdf", maxCharacters);
                    return toExtractionOutcome(ocrReading, true, false);
                }
            }

            boolean repairReversed = quality.verdict() == TextQuality.Verdict.REVERSED;
            if (repairReversed) {
                log.info("Repairing visual-order REVERSED Persian text layer on PDF doc id={}", doc.getId());
            }
            return toExtractionOutcome(textReading, false, repairReversed);
        }

        // Office & Rich Documents (.docx, .xlsx, .pptx, .odt, .rtf, etc.) -> Fast TEXT Lane
        TikaReading officeReading = tikaClient.read(
                TikaClient.Lane.TEXT, null,
                () -> openUnchecked(doc.getStoredPath()),
                fileSize, doc.getContentType(), ext, maxCharacters);
        return toExtractionOutcome(officeReading, officeReading.ocrBlocks() > 0, false);
    }

    private ExtractionOutcome toExtractionOutcome(TikaReading reading, boolean ocrUsed, boolean repairReversed) {
        List<SmartTextChunker.SourceUnit> sourceUnits = new ArrayList<>();
        long totalChars = 0L;

        for (TikaReading.Unit u : reading.units()) {
            String layer = u.layer() != null ? u.layer() : "";
            if (repairReversed && !layer.isBlank()) {
                layer = TextQuality.repaired(layer);
            }
            String ocr = u.ocr() != null ? u.ocr() : "";
            String merged = (!layer.isBlank() && !ocr.isBlank())
                    ? layer + "\n" + ocr
                    : (!layer.isBlank() ? layer : ocr);

            String normalized = PersianTextNormalizer.normalize(merged);
            if (!normalized.isBlank()) {
                sourceUnits.add(new SmartTextChunker.SourceUnit(
                        u.number(), u.toPersianLocationLabel(), normalized));
                totalChars += normalized.length();
            }
        }

        int pageCount = reading.pages() > 0 ? reading.pages() : sourceUnits.size();
        return new ExtractionOutcome(sourceUnits, pageCount, ocrUsed || reading.ocrBlocks() > 0, totalChars);
    }

    private Map<String, Object> buildScopeMetadata(KnowledgeDocument doc) {
        Map<String, Object> meta = new LinkedHashMap<>();
        if (doc.isGlobalScope()) {
            meta.put("document_scope", "GLOBAL");
        } else {
            meta.put("document_scope", "SCOPED");
            String assignedIds = doc.getAssignedChatBots().stream()
                    .map(ChatBot::getId)
                    .filter(Objects::nonNull)
                    .sorted()
                    .map(String::valueOf)
                    .collect(Collectors.joining(","));
            meta.put("assigned_chatbot_ids", assignedIds);

            Set<String> tags = new LinkedHashSet<>();
            for (ChatBot bot : doc.getAssignedChatBots()) {
                if (bot.getRagFilterKey() != null && !bot.getRagFilterKey().isBlank()) {
                    Arrays.stream(bot.getRagFilterKey().split(","))
                            .map(String::trim)
                            .filter(s -> !s.isEmpty())
                            .forEach(tags::add);
                }
            }
            if (!tags.isEmpty()) {
                meta.put("chatbot_id", String.join(",", tags));
            }
        }
        return meta;
    }

    private void deleteExistingVectorChunks(KnowledgeDocument doc) {
        if (doc.getVectorChunkIds() == null || doc.getVectorChunkIds().isBlank()) {
            return;
        }
        List<String> ids = Arrays.stream(doc.getVectorChunkIds().split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
        if (!ids.isEmpty()) {
            if (jdbcChunkStore != null) {
                try {
                    jdbcChunkStore.deleteByIds(ids);
                } catch (Exception e) {
                    log.debug("JDBC delete skipped for document id={}: {}", doc.getId(), e.getMessage());
                }
            }
            if (vectorStore != null) {
                try {
                    vectorStore.delete(ids);
                    log.debug("Deleted {} vector chunk(s) from vector_store for document id={}", ids.size(), doc.getId());
                } catch (Exception e) {
                    log.warn("Failed to delete old vector chunks for document id={}: {}", doc.getId(), e.getMessage());
                }
            }
        }
    }

    private Set<Department> resolveEffectiveActorDepartments(User actor) {
        if (actor == null || actor.getDepartments() == null || actor.getDepartments().isEmpty()) {
            return Collections.emptySet();
        }
        if (departmentRepository == null) {
            return actor.getDepartments();
        }
        return DepartmentHierarchyUtil.expandWithDescendants(
                actor.getDepartments(), departmentRepository.findAll(), false);
    }

    private Set<ChatBot> resolveAuthorizedChatBots(Collection<Long> chatbotIds, User actor, boolean isFullAdmin) {
        if (chatbotIds == null || chatbotIds.isEmpty()) {
            return Collections.emptySet();
        }
        List<ChatBot> found = chatBotRepository.findAllById(chatbotIds);
        if (isFullAdmin) {
            return new HashSet<>(found);
        }
        Set<Long> allowedDeptIds = resolveEffectiveActorDepartments(actor).stream()
                .map(Department::getId)
                .collect(Collectors.toSet());
        Set<ChatBot> authorized = new HashSet<>();
        for (ChatBot bot : found) {
            if (bot.getDepartment() != null && allowedDeptIds.contains(bot.getDepartment().getId())) {
                authorized.add(bot);
            } else {
                throw new SecurityException("دسترسی غیرمجاز به چت‌بات خارج از واحد سازمانی شما: " + bot.getName());
            }
        }
        return authorized;
    }

    private Department determineOwningDepartment(Set<ChatBot> bots, User uploader) {
        if (bots != null && !bots.isEmpty()) {
            return bots.iterator().next().getDepartment();
        }
        if (uploader != null && uploader.getDepartments() != null && !uploader.getDepartments().isEmpty()) {
            return uploader.getDepartments().iterator().next();
        }
        return null;
    }

    private KnowledgeDocument loadAuthorizedDocument(Long documentId, User actor, boolean isFullAdmin) {
        KnowledgeDocument doc = documentRepository.findById(documentId)
                .orElseThrow(() -> new IllegalArgumentException("سند مورد نظر یافت نشد: " + documentId));
        if (isFullAdmin) {
            return doc;
        }
        Set<Long> allowedDeptIds = resolveEffectiveActorDepartments(actor).stream()
                .map(Department::getId)
                .collect(Collectors.toSet());
        boolean ownsDepartment = doc.getDepartment() != null && allowedDeptIds.contains(doc.getDepartment().getId());
        boolean ownsAssignedBot = !doc.isGlobalScope() && doc.getAssignedChatBots().stream()
                .anyMatch(cb -> cb.getDepartment() != null && allowedDeptIds.contains(cb.getDepartment().getId()));
        if (!ownsDepartment && !ownsAssignedBot) {
            throw new SecurityException("شما مجوز مدیریت این سند را ندارید");
        }
        return doc;
    }

    private InputStream openUnchecked(String storedPath) {
        try {
            return storageService.openStream(storedPath);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private void updateStatus(Long documentId, KnowledgeDocument.Status status, String errorMsg) {
        documentRepository.findById(documentId).ifPresent(d -> {
            d.setStatus(status);
            d.setErrorMessage(errorMsg);
            documentRepository.save(d);
        });
    }

    private void markFailed(Long documentId, String safeMessage) {
        documentRepository.findById(documentId).ifPresent(d -> {
            d.setStatus(KnowledgeDocument.Status.FAILED);
            d.setErrorMessage(safeTruncate(safeMessage, 950));
            documentRepository.save(d);
        });
    }

    private static String safeTruncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
}
