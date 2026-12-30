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
import com.hnp.privatechatbot.dto.PageView;
import com.hnp.privatechatbot.repository.DocumentFilters;
import com.hnp.privatechatbot.repository.DocumentJobRepository;
import com.hnp.privatechatbot.repository.DocumentJobRepository.Ticket;
import jakarta.annotation.PreDestroy;
import java.util.concurrent.*;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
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

    /** Chunk scope of a document that is excluded from every answer. */
    static final String DISABLED_SCOPE = "DISABLED";

    /** Plain-text extensions read directly as UTF-8 without requiring a running Tika container. */
    private static final Set<String> DIRECT_UTF8_EXTENSIONS = Set.of(
            "txt", "md", "markdown", "csv", "tsv", "json", "jsonl", "log", "yml", "yaml"
    );

    /** Image extensions routed directly to the Tesseract OCR Tika lane. */
    private static final Set<String> IMAGE_OCR_EXTENSIONS = Set.of(
            "png", "jpg", "jpeg", "tif", "tiff", "bmp", "webp", "gif"
    );


    private final KnowledgeDocumentRepository documentRepository;
    private final ChatBotRepository chatBotRepository;
    private final DocumentStorageService storageService;
    private final TikaClient tikaClient;
    private final VectorStore vectorStore;

    private DepartmentRepository departmentRepository;
    private PgVectorJdbcChunkStore jdbcChunkStore;
    private ChatbotDelegationService chatbotDelegationService;

    @Autowired(required = false)
    public void setChatbotDelegationService(ChatbotDelegationService chatbotDelegationService) {
        this.chatbotDelegationService = chatbotDelegationService;
    }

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

    @Value("${app.rag.chunking:STRUCTURED}")
    private String chunkingMode = "STRUCTURED";

    @Value("${app.rag.chunk-size:1800}")
    private int chunkSize = 1800;

    @Value("${app.rag.chunk-max-size:2600}")
    private int chunkMaxSize = 2600;

    @Value("${app.rag.chunk-overlap:200}")
    private int chunkOverlap = 200;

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

    @Autowired private DocumentJobRepository jobs;
    @Autowired private DocumentCatalogService catalog;
    @Autowired private DocumentIndexService index;
    @Autowired private DocumentScanService scanner;
    @Autowired private org.springframework.context.ApplicationEventPublisher events;
    @Value("${app.jobs.max-attempts:4}")
    private int maxAttempts = 4;
    private final ScheduledExecutorService leases = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("document-lease").factory());
    private final AtomicBoolean pendingPoll = new AtomicBoolean();

    /** Delayed retries and node recovery must also work without any new uploads. */
    @EventListener(ApplicationReadyEvent.class)
    public void resumeInterruptedIngestions() {
        leases.scheduleWithFixedDelay(this::triggerQueueDrain,0,5,TimeUnit.SECONDS);
    }

    /** Stop heartbeats so unfinished jobs become reclaimable after shutdown. */
    @PreDestroy
    public void shutdownJobs() {
        leases.shutdownNow();
    }

    /** Provide job state only for the documents already authorized by the caller. */
    public Map<Long,DocumentJobRepository.View> jobViews(List<KnowledgeDocument> docs) {
        return jobs.views(docs.stream().map(KnowledgeDocument::getId).toList());
    }

    /** Apply a control to a document within the same department boundary as reindex. */
    @Transactional
    public boolean controlJob(Long id, String action, User actor, boolean fullAdmin) {
        jobs.lockDocument(id);
        loadAuthorizedDocument(id,actor,fullAdmin);
        return jobs.control(id,action);
    }

    /** Disable automatic submission for synchronous clients. */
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
        Map<Long, KnowledgeDocument> merged = new LinkedHashMap<>();
        if (hasDepartmentDocumentPermission(actor)) {
            Set<Department> effectiveDepts = resolveEffectiveActorDepartments(actor);
            if (!effectiveDepts.isEmpty()) {
                for (KnowledgeDocument d : documentRepository.findVisibleForDepartments(effectiveDepts)) {
                    merged.put(d.getId(), d);
                }
            }
        }
        Set<Long> delegatedBotIds = resolveDelegatedRagBotIds(actor);
        if (!delegatedBotIds.isEmpty()) {
            for (KnowledgeDocument d : documentRepository.findVisibleForChatBotIds(delegatedBotIds)) {
                merged.putIfAbsent(d.getId(), d);
            }
        }
        List<KnowledgeDocument> list = new ArrayList<>(merged.values());
        list.sort(Comparator.comparing(KnowledgeDocument::getCreatedAt,
                Comparator.nullsLast(Comparator.reverseOrder())));
        return list;
    }

    /** Totals of the caller's documents. They ignore the search text and filters of the list. */
    public record DocumentCounts(long total, long indexed, long active, long failed) {
    }

    /** Counts the caller's documents for the tiles above the list. */
    @Transactional(readOnly = true)
    public DocumentCounts countDocuments(User actor, boolean isFullAdmin) {
        var visible = visibleDocuments(actor, isFullAdmin);
        return new DocumentCounts(documentRepository.count(visible),
                documentRepository.count(visible.and(DocumentFilters.state(DocumentFilters.State.INDEXED))),
                documentRepository.count(visible.and(DocumentFilters.state(DocumentFilters.State.ACTIVE))),
                documentRepository.count(visible.and(DocumentFilters.state(DocumentFilters.State.FAILED))));
    }

    /**
     * One page of the documents the caller may manage, newest first.
     *
     * @param q     text to find in the file name, catalog title or number, chatbots, department or uploader
     * @param botId only documents this chatbot can answer from, including shared ones, or null for all
     */
    @Transactional(readOnly = true)
    public PageView<KnowledgeDocument> searchDocuments(User actor, boolean isFullAdmin, String q, Long botId,
                                                       DocumentFilters.State state, int page) {
        var filter = visibleDocuments(actor, isFullAdmin)
                .and(DocumentFilters.state(state)).and(DocumentFilters.text(q));
        if (botId != null) {
            filter = filter.and(DocumentFilters.usedBy(botId));
        }
        var wanted = filter;
        Sort newest = Sort.by(Sort.Direction.DESC, "createdAt", "id");
        return PageView.load(q, page, pageable -> documentRepository.findAll(wanted,
                PageRequest.of(pageable.getPageNumber(), pageable.getPageSize(), newest)));
    }

    /** The requested documents, without those the caller may not manage. Used by the status poll of one page. */
    @Transactional(readOnly = true)
    public List<KnowledgeDocument> findDocuments(User actor, boolean isFullAdmin, Collection<Long> ids) {
        return ids.isEmpty() ? List.of() : documentRepository.findAll(
                visibleDocuments(actor, isFullAdmin).and((doc, query, cb) -> doc.get("id").in(ids)));
    }

    /** Database form of the access rule in {@link #listDocumentsForUser}. */
    private Specification<KnowledgeDocument> visibleDocuments(User actor, boolean isFullAdmin) {
        if (isFullAdmin) {
            return Specification.unrestricted();
        }
        return DocumentFilters.visibleTo(hasDepartmentDocumentPermission(actor)
                ? resolveEffectiveActorDepartments(actor) : Set.of(), resolveDelegatedRagBotIds(actor));
    }

    /** Returns all chatbots for which the caller is authorized to upload or assign RAG documents. */
    @Transactional(readOnly = true)
    public List<ChatBot> listAuthorizedRagChatBots(User actor, boolean isFullAdmin) {
        if (isFullAdmin) {
            return chatBotRepository.findAll();
        }
        Map<Long, ChatBot> merged = new LinkedHashMap<>();
        if (hasDepartmentDocumentPermission(actor)) {
            Set<Department> effectiveDepts = resolveEffectiveActorDepartments(actor);
            if (!effectiveDepts.isEmpty()) {
                for (ChatBot b : chatBotRepository.findByDepartmentIn(effectiveDepts)) {
                    merged.put(b.getId(), b);
                }
            }
        }
        if (chatbotDelegationService != null && actor != null) {
            for (ChatBot b : chatbotDelegationService.ragManagedChatbots(actor)) {
                merged.putIfAbsent(b.getId(), b);
            }
        }
        return new ArrayList<>(merged.values());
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

        // Only full administrators may upload system-wide GLOBAL documents; department managers are restricted to their own chatbots.
        if (!isFullAdmin && globalScope) {
            throw new SecurityException("بارگذاری سند عمومی برای همه چت‌بات‌ها فقط برای مدیر کل سامانه مجاز است.");
        }
        boolean effectiveGlobal = isFullAdmin && globalScope;
        Set<ChatBot> resolvedBots = resolveAuthorizedChatBots(chatbotIds, uploader, isFullAdmin);
        if (!effectiveGlobal && resolvedBots.isEmpty()) {
            throw new IllegalArgumentException("لطفاً حداقل یک چت‌بات مجاز را برای اختصاص سند انتخاب کنید (یا حالت عمومی را فعال نمایید)");
        }

        List<KnowledgeDocument> created = new ArrayList<>();
        boolean duplicate = false;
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

            if (index != null) {
                boolean registered = false;
                try {
                    registered = index.register(doc);
                    if (!registered) {
                        duplicate = true;
                        continue;
                    }
                } finally {
                    if (!registered) storageService.deleteQuietly(doc.getStoredPath());
                }
            }
            KnowledgeDocument saved = index == null ? documentRepository.save(doc) : doc;
            created.add(saved);
            enqueueAsync(saved.getId());
        }

        if (created.isEmpty() && !duplicate) {
            throw new IllegalArgumentException("فایل‌های انتخاب‌شده خالی بودند");
        }
        return created;
    }

    /**
     * Atomically validates and commits categories, chatbot assignments, document-level audience restrictions,
     * and live vector scope metadata under a single document lock and transaction (A02).
     * Any validation error (e.g., unknown username, invalid role, empty restricted audience) rolls back cleanly
     * before any scope or vector change becomes visible.
     */
    @Transactional
    public KnowledgeDocument updateAssignmentsAtomically(Long documentId,
                                                         boolean globalScope,
                                                         Collection<Long> chatbotIds,
                                                         boolean withCategories,
                                                         Collection<Long> categoryIds,
                                                         boolean withAudience,
                                                         boolean restrictedAudience,
                                                         Collection<Long> allowedRoleIds,
                                                         Collection<String> allowedUsernames,
                                                         User actor,
                                                         boolean isFullAdmin) {
        if (jobs != null) jobs.lockDocument(documentId);
        KnowledgeDocument doc = loadAuthorizedDocument(documentId, actor, isFullAdmin);

        // 1. Validate everything BEFORE mutating any relational or vector state.
        if (!isFullAdmin && globalScope) {
            throw new SecurityException("عمومی‌سازی سند برای همه چت‌بات‌ها فقط برای مدیر کل سامانه مجاز است.");
        }
        boolean effectiveGlobal = isFullAdmin && globalScope;
        Set<ChatBot> resolvedBots = resolveAuthorizedChatBots(chatbotIds, actor, isFullAdmin);

        Set<ChatBot> preservedExternalBots = new HashSet<>();
        if (!isFullAdmin) {
            Set<Long> manageableBotIds = resolveManageableRagBotIds(actor);
            for (ChatBot existingBot : doc.getAssignedChatBots()) {
                if (!manageableBotIds.contains(existingBot.getId())) {
                    preservedExternalBots.add(existingBot);
                }
            }
        }
        Set<ChatBot> finalBots = new HashSet<>(preservedExternalBots);
        finalBots.addAll(resolvedBots);

        if (!effectiveGlobal && finalBots.isEmpty()) {
            throw new IllegalArgumentException("لطفاً حداقل یک چت‌بات را انتخاب کنید یا حالت عمومی را فعال نمایید");
        }

        Set<Long> wantedCategories = null;
        if (withCategories && accessService != null) {
            Set<Long> candidate = categoryIds == null ? Set.of() : new HashSet<>(categoryIds);
            if (!candidate.equals(categoriesOf(doc))) {
                requireSoleControl(doc, actor, isFullAdmin);
                accessService.requireCategories(candidate);
                wantedCategories = candidate;
            }
        }

        ChatbotAccessService.ValidatedAudience validatedAudience = null;
        if (withAudience && isFullAdmin && accessService != null) {
            validatedAudience = accessService.validateDocumentAudience(
                    restrictedAudience, allowedRoleIds, allowedUsernames);
        }

        // 2. Apply all validated mutations atomically inside one transaction.
        if (wantedCategories != null) {
            accessService.saveDocumentCategories(documentId, wantedCategories);
        }

        doc.setGlobalScope(effectiveGlobal);
        doc.getAssignedChatBots().clear();
        doc.getAssignedChatBots().addAll(finalBots);
        if (doc.getDepartment() == null && !resolvedBots.isEmpty()) {
            doc.setDepartment(resolvedBots.iterator().next().getDepartment());
        }
        if (validatedAudience != null) {
            doc.setRestrictedAudience(validatedAudience.restricted());
            accessService.applyValidatedDocumentAudience(documentId, validatedAudience);
        }

        if (index != null) {
            index.changeScope(doc, buildScopeMetadata(doc));
            catalogChanged();
            return documentRepository.save(doc);
        }
        doc.setStatus(KnowledgeDocument.Status.QUEUED);
        doc.setErrorMessage(null);
        KnowledgeDocument saved = documentRepository.save(doc);
        enqueueAsync(saved.getId());
        return saved;
    }

    /** Apply live vector scope changes within the document assignment transaction. */
    @Transactional
    public KnowledgeDocument updateAssignments(Long documentId,
                                               boolean globalScope,
                                               Collection<Long> chatbotIds,
                                               User actor,
                                               boolean isFullAdmin) {
        return updateAssignmentsAtomically(documentId, globalScope, chatbotIds,
                false, List.of(), false, false, List.of(), List.of(), actor, isFullAdmin);
    }

    /** Queues an existing document for fresh extraction and vector re-embedding. */
    @Transactional
    public void triggerReindex(Long documentId, User actor, boolean isFullAdmin) {
        if (jobs != null) jobs.lockDocument(documentId);
        KnowledgeDocument doc = loadAuthorizedDocument(documentId, actor, isFullAdmin);
        if (jobs != null) {
            if (doc.getStoredPath().startsWith("external://")) throw new IllegalArgumentException("این سند فایل اصلی ندارد.");
            jobs.reset(documentId);
            if (doc.getStatus()==KnowledgeDocument.Status.INDEXED) {
                enqueueAsync(doc.getId());
                return;
            }
        }
        doc.setStatus(KnowledgeDocument.Status.QUEUED);
        doc.setErrorMessage(null);
        documentRepository.save(doc);
        enqueueAsync(doc.getId());
    }

    /**
     * Queues all authorized native documents for low-priority background re-chunking and re-embedding
     * (Phase R1.2 "Re-index all"), skipping virtual {@code external://} records and jobs already in flight.
     */
    @Transactional
    public int triggerReindexAll(User actor, boolean isFullAdmin) {
        List<KnowledgeDocument> docs = listDocumentsForUser(actor, isFullAdmin);
        int queuedCount = 0;
        for (KnowledgeDocument doc : docs) {
            if (doc.getStoredPath() == null || doc.getStoredPath().startsWith("external://")) {
                continue;
            }
            if (jobs != null) {
                try {
                    if (jobs.queueLowPriorityReindex(doc.getId())) {
                        queuedCount++;
                    }
                } catch (DocumentJobRepository.Revoked ignored) {
                    // Document deleted concurrently; skip
                }
            } else {
                doc.setStatus(KnowledgeDocument.Status.QUEUED);
                doc.setErrorMessage(null);
                documentRepository.save(doc);
                queuedCount++;
            }
        }
        if (queuedCount > 0) {
            triggerQueueDrain();
        }
        log.info("Queued {} document(s) for low-priority bulk re-indexing (fullAdmin={})", queuedCount, isFullAdmin);
        return queuedCount;
    }

    /**
     * Deletes a document completely: removes its vector chunks from {@code vector_store},
     * deletes the physical file from {@code data/}, and removes the database record.
     */
    @Transactional
    public void deleteDocument(Long documentId, User actor, boolean isFullAdmin) {
        if (jobs != null) jobs.lockDocument(documentId);
        KnowledgeDocument doc = loadAuthorizedDocument(documentId, actor, isFullAdmin);
        requireSoleControl(doc, actor, isFullAdmin);
        deleteExistingVectorChunks(doc);
        if (doc.getStoredPath() != null && !doc.getStoredPath().startsWith("external://")) {
            storageService.deleteAfterCommit(doc.getStoredPath());
        }
        documentRepository.delete(doc);
        catalogChanged();
        log.info("Deleted knowledge document id={}, file='{}'", documentId, doc.getOriginalFilename());
    }

    /**
     * Includes a document in answers or leaves it out without deleting anything. The change applies to the
     * next question, because it rewrites only the live scope of the stored chunks.
     */
    @Transactional
    public void setEnabled(Long documentId, boolean enabled, User actor, boolean isFullAdmin) {
        if (jobs != null) jobs.lockDocument(documentId);
        KnowledgeDocument doc = loadAuthorizedDocument(documentId, actor, isFullAdmin);
        requireSoleControl(doc, actor, isFullAdmin);
        if (doc.isEnabled() == enabled) return;
        doc.setEnabled(enabled);
        if (index != null) index.changeScope(doc, buildScopeMetadata(doc));
        documentRepository.save(doc);
        catalogChanged();
        log.info("Knowledge document {}: id={}, actor={}", enabled ? "enabled" : "disabled", documentId,
                actor != null ? actor.getUsername() : "admin");
    }

    /**
     * Marks a document as valid, superseded or draft, or returns the decision to the automatic rule with null.
     * It needs the same authority as disabling, because it changes the answers of every assigned chatbot.
     */
    @Transactional
    public void setValidity(Long documentId, KnowledgeDocument.Validity validity, User actor, boolean isFullAdmin) {
        if (jobs != null) jobs.lockDocument(documentId);
        KnowledgeDocument doc = loadAuthorizedDocument(documentId, actor, isFullAdmin);
        requireSoleControl(doc, actor, isFullAdmin);
        doc.setValidityLocked(validity != null);
        applyValidity(doc, validity == null ? KnowledgeDocument.Validity.VALID : validity);
        catalogChanged();
        log.info("Knowledge document validity set: id={}, validity={}, actor={}", documentId,
                validity == null ? "AUTOMATIC" : validity, actor != null ? actor.getUsername() : "admin");
    }

    /** Absent in unit tests that do not use categories. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ChatbotAccessService accessService;

    /** Replaces the categories. They decide what limited users of every assigned chatbot may read. */
    @Transactional
    public void setCategories(Long documentId, Collection<Long> categoryIds, User actor, boolean isFullAdmin) {
        KnowledgeDocument doc = loadAuthorizedDocument(documentId, actor, isFullAdmin);
        Set<Long> wanted = new HashSet<>(categoryIds);
        if (wanted.equals(categoriesOf(doc))) return;
        requireSoleControl(doc, actor, isFullAdmin);
        accessService.requireCategories(wanted);
        accessService.saveDocumentCategories(documentId, wanted);
        log.info("Knowledge document categories set: id={}, categories={}, actor={}", documentId, wanted,
                actor != null ? actor.getUsername() : "admin");
    }

    /** Adds or removes one category and keeps the others. */
    @Transactional
    public void changeCategory(Long documentId, long categoryId, boolean add, User actor, boolean isFullAdmin) {
        Set<Long> wanted = categoriesOf(loadAuthorizedDocument(documentId, actor, isFullAdmin));
        if (add) wanted.add(categoryId);
        else wanted.remove(categoryId);
        setCategories(documentId, wanted, actor, isFullAdmin);
    }

    private Set<Long> categoriesOf(KnowledgeDocument doc) {
        return new HashSet<>(accessService.categoriesByDocument(List.of(doc)).getOrDefault(doc.getId(), List.of()));
    }

    /** Stores the automatic decision. A value that a person chose in the meantime stays. */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
    public void applyAutomaticValidity(long documentId, KnowledgeDocument.Validity validity) {
        jobs.lockDocument(documentId);
        KnowledgeDocument doc = documentRepository.findById(documentId).orElse(null);
        if (doc == null || doc.isValidityLocked() || doc.getValidity() == validity) return;
        applyValidity(doc, validity);
        log.info("Knowledge document validity changed automatically: id={}, validity={}", documentId, validity);
    }

    private void applyValidity(KnowledgeDocument doc, KnowledgeDocument.Validity validity) {
        doc.setValidity(validity);
        documentRepository.save(doc);
        if (index != null) index.changeValidity(doc, validityMetadata(doc));
    }

    /** Chunk metadata of a document that is not valid. A valid document has none, like documents from before V11. */
    private Map<String, Object> validityMetadata(KnowledgeDocument doc) {
        if (doc.getValidity() == KnowledgeDocument.Validity.VALID) return Map.of();
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put(DocumentHistory.VALIDITY, doc.getValidity().name());
        if (doc.getValidity() == KnowledgeDocument.Validity.SUPERSEDED && catalog != null && doc.getId() != null) {
            var entry = catalog.entries(List.of(doc.getId())).get(doc.getId());
            if (entry != null && !entry.revision().isBlank()) meta.put(DocumentHistory.REVISION, entry.revision());
        }
        return meta;
    }

    /** Lets {@link DocumentValidityService} compare the revisions again after this transaction. */
    private void catalogChanged() {
        if (events != null) events.publishEvent(new DocumentValidityService.CatalogChanged());
    }

    /** Actions that affect every chatbot of a document need authority over all of them. */
    private void requireSoleControl(KnowledgeDocument doc, User actor, boolean isFullAdmin) {
        if (isFullAdmin) return;
        if (doc.isGlobalScope()) {
            throw new SecurityException("حذف یا غیرفعال‌کردن اسناد عمومی سامانه فقط برای مدیر کل مجاز است");
        }
        Set<Long> manageableBotIds = resolveManageableRagBotIds(actor);
        boolean hasExternalBot = doc.getAssignedChatBots().stream()
                .anyMatch(cb -> !manageableBotIds.contains(cb.getId()));
        if (hasExternalBot) {
            throw new SecurityException("این سند به چت‌بات‌های دیگری نیز متصل است؛ ابتدا فقط تخصیص چت‌بات خودتان را بردارید");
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
        return tikaQueue.exclusive(() -> {
            if (jobs == null) return processDocumentBody(documentId,null);
            Ticket ticket = jobs.claim(documentId);
            if (ticket == null) return ProcessingResult.DONE;
            var renewal = leases.scheduleWithFixedDelay(() -> {
                try {
                    jobs.renew(ticket);
                } catch (RuntimeException e) {
                    log.warn("Lease renewal failed for document id={}",documentId);
                }
            },30,30,TimeUnit.SECONDS);
            try {
                return processDocumentBody(documentId,ticket);
            } catch (DocumentJobRepository.Revoked revoked) {
                log.info("Worker stopped at checkpoint for document id={}",documentId);
                return ProcessingResult.DONE;
            } finally {
                renewal.cancel(false);
                jobs.release(ticket);
            }
        });
    }

    /** Classify refusals separately from transient infrastructure errors. Never display raw provider output. */
    private void recordFailure(Ticket ticket, Exception error) {
        boolean unavailable = error instanceof TikaClient.Unavailable || error instanceof StorageUnavailableException
                || StorageUnavailableException.findIn(error).isPresent() || error instanceof InterruptedException;
        boolean permanent = error instanceof DocumentScanService.Rejected || error instanceof TikaClient.Refused
                || error instanceof IllegalArgumentException;
        int delay = !permanent && (unavailable || ticket.attempt() < Math.max(1,maxAttempts))
                ? Math.min(300,Math.max(2,tikaRetryDelaySeconds) * (1 << Math.min(4,ticket.attempt()-1))) : 0;
        String message = switch (error) {
            case TikaClient.Unavailable e -> "سرویس استخراج متن در دسترس نیست.";
            case TikaClient.Refused e -> "قالب فایل قابل پردازش نیست.";
            case DocumentScanService.Rejected e -> "بررسی سلامت فایل یا اسکن امنیتی ناموفق بود.";
            case StorageUnavailableException e -> "فضای ذخیره‌سازی در دسترس نیست.";
            case InterruptedException e -> "پردازش متوقف شد.";
            default -> "خطا در مرحلهٔ مشخص‌شده. تنظیمات و گزارش سرور را بررسی کنید.";
        };
        log.warn("Document job id={} attempt={} failed ({}) retrySeconds={}",
                ticket.id(),ticket.attempt(),error.getClass().getSimpleName(),delay);
        jobs.failure(ticket,message,delay);
        if (error instanceof InterruptedException) Thread.currentThread().interrupt();
    }

    /** Extract one immutable file and publish only after validation. */
    private ProcessingResult processDocumentBody(Long documentId, Ticket ticket) {
            Optional<KnowledgeDocument> opt = documentRepository.findById(documentId);
            if (opt.isEmpty()) {
                return ProcessingResult.DONE;
            }
            KnowledgeDocument doc = opt.get();

            try {
                if (ticket != null && !"INDEX".equals(ticket.kind())) {
                    catalog.processCover(ticket,doc);
                    return ProcessingResult.DONE;
                }
                if (!storageService.exists(doc.getStoredPath())) {
                    if (ticket != null) jobs.failure(ticket,"فایل اصلی پیدا نشد.",0);
                    else markFailed(documentId, "فایل فیزیکی در پوشه data یافت نشد: " + doc.getStoredPath());
                    return ProcessingResult.DONE;
                }

                if (ticket != null) {
                    if (scanner.enabled()) jobs.progress(ticket,"SCANNING",4);
                    scanner.verify(doc);
                    jobs.progress(ticket,"EXTRACTING",10);
                } else updateStatus(documentId, KnowledgeDocument.Status.EXTRACTING, null);

                // Spreadsheets are counted locally. Their profile chunk answers aggregate questions,
                // and only a bounded set of rows is embedded for lookup.
                String extension = fileExtension(doc);
                boolean tabularDocument = TabularTable.supports(extension) || Set.of("xls").contains(extension);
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
                    extracted = extractDocumentUnits(doc,ticket);
                    if (Set.of("xls").contains(extension)) {
                        chunks = SmartTextChunker.chunkSpreadsheetRows(extracted.units(), chunkSize);
                    } else if ("FIXED".equalsIgnoreCase(chunkingMode)) {
                        chunks = SmartTextChunker.chunkUnits(extracted.units(), chunkSize, chunkOverlap);
                    } else {
                        chunks = SmartTextChunker.chunkSections(
                                extracted.units(), chunkSize, Math.max(chunkSize, chunkMaxSize), chunkOverlap);
                    }
                }

                if (chunks.isEmpty()) {
                    if (ticket != null) jobs.failure(ticket,"متن قابل استخراجی پیدا نشد.",0);
                    else markFailed(documentId, "متن قابل استخراجی در این سند یافت نشد (ممکن است تصویر بدون متن یا فایل رمزگذاری‌شده باشد)");
                    return ProcessingResult.DONE;
                }

                // 2. Embed chunks into VectorStore
                if (ticket != null) jobs.progress(ticket,"METADATA",25);
                else updateStatus(documentId, KnowledgeDocument.Status.EMBEDDING, null);

                KnowledgeDocument current = documentRepository.findById(documentId).orElse(null);
                if (current == null) {
                    return ProcessingResult.DONE;
                }

                if (ticket == null && vectorStore == null) {
                    markFailed(documentId, "سرویس پایگاه داده برداری (pgVector / VectorStore) در دسترس نیست");
                    return ProcessingResult.DONE;
                }

                List<String> chunkIds = new ArrayList<>(chunks.size());
                List<Document> vectorDocs = new ArrayList<>(chunks.size());
                Map<String, Object> scopeMeta = buildScopeMetadata(current);
                scopeMeta.putAll(validityMetadata(current));

                // Phase R1.3: Extract cover catalog identity upfront so every non-tabular chunk carries a
                // self-describing contextual header ([<type> <number> | <subject> | <section_path>]) into embedding.
                com.hnp.privatechatbot.dto.CatalogEntry coverEntry = tabularDocument
                        ? null
                        : extractCoverBeforeEmbedding(current, chunks);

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
                    if (chunk.pageEnd() > chunk.unitNumber()) {
                        metadata.put("page_end", chunk.pageEnd());
                    }
                    if (chunk.unitLabel() != null && !chunk.unitLabel().isBlank()) {
                        metadata.put("unit_label", chunk.unitLabel());
                    }
                    if (chunk.sectionPath() != null && !chunk.sectionPath().isBlank()) {
                        metadata.put("section_path", chunk.sectionPath());
                    }

                    // Correct corroborated visual-order headers before generating new vectors.
                    String text = CatalogExtractor.repairHeader(current.getOriginalFilename(), chunk.text());
                    if (!tabularDocument) {
                        String contextHeader = buildChunkContextHeader(coverEntry, current.getOriginalFilename(), chunk.sectionPath());
                        if (!contextHeader.isBlank()) {
                            metadata.put("context_header", contextHeader);
                            text = contextHeader + "\n" + text;
                        }
                    }
                    vectorDocs.add(new Document(uuid, text, metadata));
                    chunkIds.add(uuid);
                }

                if (ticket != null) {
                    index.stage(ticket,vectorDocs);
                } else {
                    // Standalone vector store clients have no persistent job tables.
                    vectorStore.add(vectorDocs);
                }

                current.setStatus(KnowledgeDocument.Status.INDEXED);
                current.setChunkCount(vectorDocs.size());
                current.setPageCount(extracted.pageCount());
                current.setOcrUsed(extracted.ocrUsed());
                current.setExtractedChars(extracted.totalChars());
                current.setVectorChunkIds(String.join(",", chunkIds));
                current.setErrorMessage(null);
                current.setIndexedAt(LocalDateTime.now());
                if (ticket != null) index.publish(ticket,current,vectorDocs);
                else documentRepository.save(current);

                log.info("Indexed knowledge document id={}, file='{}', chunks={}, pages={}, ocr={}",
                        current.getId(), current.getOriginalFilename(),
                        vectorDocs.size(), extracted.pageCount(), extracted.ocrUsed());
                return ProcessingResult.DONE;
            } catch (DocumentJobRepository.Revoked revoked) {
                throw revoked;
            } catch (Exception error) {
                if (ticket != null) {
                    recordFailure(ticket,error);
                } else if (error instanceof TikaClient.Unavailable || error instanceof StorageUnavailableException
                        || error instanceof InterruptedException || StorageUnavailableException.findIn(error).isPresent()) {
                    updateStatus(documentId,KnowledgeDocument.Status.QUEUED,error instanceof TikaClient.Unavailable ? "در انتظار Apache Tika" : "در انتظار تلاش مجدد");
                    return ProcessingResult.DEFERRED_TIKA_UNAVAILABLE;
                } else {
                    markFailed(documentId,"پردازش سند ناموفق بود.");
                }
                return ProcessingResult.DONE;
            }
    }

    /** Normalized extraction result with source coordinates. */
    private record ExtractionOutcome(
            List<SmartTextChunker.SourceUnit> units,
            int pageCount,
            boolean ocrUsed,
            long totalChars
    ) {}

    private void enqueueAsync(Long documentId) {
        triggerQueueDrain();
    }

    /** Submits a priority queue drain pass on the single-threaded worker so queued files process strictly one at a time. */
    private void triggerQueueDrain() {
        if (!asyncSubmissionEnabled) {
            return;
        }
        if (pendingPoll.compareAndSet(false,true)) {
            tikaQueue.submit(() -> {
                pendingPoll.set(false);
                drainQueuedDocumentsSequentially();
            });
        }
    }

    /**
     * Claim one ready job at a time. Standalone callers without a job repository use creation order.
     * If Tika is offline, plain-text UTF-8 files still complete immediately while Tika-dependent files
     * remain {@code QUEUED} and a retry pass is scheduled automatically after {@link #tikaRetryDelaySeconds}.
     */
    public void drainQueuedDocumentsSequentially() {
        if (jobs != null) {
            // Re-evaluate priority after each item and let private attachments use the shared queue.
            jobs.next().ifPresent(id -> {
                processDocumentSynchronized(id);
                triggerQueueDrain();
            });
            return;
        }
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

    private ExtractionOutcome extractDocumentUnits(KnowledgeDocument doc, Ticket ticket) throws IOException, InterruptedException {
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
            if (ticket != null) jobs.progress(ticket,"OCR",18);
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
                    if (ticket != null) jobs.progress(ticket,"OCR",18);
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
        if (!doc.isEnabled()) {
            // Matches no retrieval predicate. The real scope stays on the entity and returns on enable.
            meta.put("document_scope", DISABLED_SCOPE);
        } else if (doc.isGlobalScope()) {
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
            // Preserve persisted external API tags across queued re-indexing and disable/enable toggles (A29).
            if (doc.getExternalTags() != null && !doc.getExternalTags().isBlank()) {
                Arrays.stream(doc.getExternalTags().split(","))
                        .map(String::trim)
                        .filter(s -> !s.isEmpty())
                        .forEach(tags::add);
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

    private boolean hasDepartmentDocumentPermission(User actor) {
        if (actor == null) {
            return false;
        }
        // Backward compatibility for tests where actor has departments assigned without explicit roles/grants
        if ((actor.getRoles() == null || actor.getRoles().isEmpty())
                && resolveDelegatedRagBotIds(actor).isEmpty()) {
            return true;
        }
        return actor.hasRole("ROLE_DEPT_ADMIN")
                || actor.hasPermission(com.hnp.privatechatbot.entity.Permission.DEPT_MANAGE_DOCUMENTS);
    }

    private Set<Long> resolveDelegatedRagBotIds(User actor) {
        if (chatbotDelegationService == null || actor == null) {
            return Collections.emptySet();
        }
        return chatbotDelegationService.ragManagedChatbotIds(actor);
    }

    private Set<Long> resolveManageableRagBotIds(User actor) {
        Set<Long> ids = new HashSet<>(resolveDelegatedRagBotIds(actor));
        if (hasDepartmentDocumentPermission(actor)) {
            Set<Department> depts = resolveEffectiveActorDepartments(actor);
            if (!depts.isEmpty()) {
                chatBotRepository.findByDepartmentIn(depts).forEach(b -> ids.add(b.getId()));
            }
        }
        return ids;
    }

    private Set<ChatBot> resolveAuthorizedChatBots(Collection<Long> chatbotIds, User actor, boolean isFullAdmin) {
        if (chatbotIds == null || chatbotIds.isEmpty()) {
            return Collections.emptySet();
        }
        Set<Long> requestedIds = chatbotIds.stream().filter(Objects::nonNull).collect(Collectors.toCollection(LinkedHashSet::new));
        if (requestedIds.isEmpty()) {
            return Collections.emptySet();
        }
        List<ChatBot> found = chatBotRepository.findAllById(requestedIds);
        if (isFullAdmin) {
            return new HashSet<>(found);
        }
        if (found.size() != requestedIds.size()) {
            throw new SecurityException("یک یا چند چت‌بات انتخاب‌شده معتبر نیست یا در محدوده واحد سازمانی شما قرار ندارد.");
        }
        Set<Long> allowedDeptIds = hasDepartmentDocumentPermission(actor)
                ? resolveEffectiveActorDepartments(actor).stream().map(Department::getId).collect(Collectors.toSet())
                : Collections.emptySet();
        Set<Long> delegatedBotIds = resolveDelegatedRagBotIds(actor);

        Set<ChatBot> authorized = new HashSet<>();
        for (ChatBot bot : found) {
            boolean deptAllowed = bot.getDepartment() != null && allowedDeptIds.contains(bot.getDepartment().getId());
            boolean grantAllowed = bot.getId() != null && delegatedBotIds.contains(bot.getId());
            if (deptAllowed || grantAllowed) {
                authorized.add(bot);
            } else {
                throw new SecurityException("دسترسی غیرمجاز به چت‌بات خارج از محدوده واحد سازمانی شما: " + bot.getName());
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
        Set<Long> allowedDeptIds = hasDepartmentDocumentPermission(actor)
                ? resolveEffectiveActorDepartments(actor).stream().map(Department::getId).collect(Collectors.toSet())
                : Collections.emptySet();
        Set<Long> delegatedBotIds = resolveDelegatedRagBotIds(actor);

        if (doc.isGlobalScope()) {
            throw new SecurityException("تغییر اسناد عمومی سامانه فقط برای مدیر کل مجاز است");
        }
        boolean ownsDepartment = doc.getDepartment() != null && allowedDeptIds.contains(doc.getDepartment().getId());
        boolean ownsAssignedBot = doc.getAssignedChatBots().stream()
                .anyMatch(cb -> (cb.getDepartment() != null && allowedDeptIds.contains(cb.getDepartment().getId()))
                        || (cb.getId() != null && delegatedBotIds.contains(cb.getId())));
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

    /**
     * Resolves cover metadata prior to chunk embedding, preferring an existing administrator-verified
     * catalog entry when present and falling back to deterministic {@link CatalogExtractor} cover parsing.
     */
    private com.hnp.privatechatbot.dto.CatalogEntry extractCoverBeforeEmbedding(
            KnowledgeDocument doc, List<SmartTextChunker.TextChunk> chunks) {
        if (catalog != null && doc.getId() != null) {
            try {
                com.hnp.privatechatbot.dto.CatalogEntry existing = catalog.entries().get(doc.getId());
                if (existing != null && existing.verified()) {
                    return existing;
                }
            } catch (RuntimeException ignored) {
                // Proceed with fresh deterministic cover extraction when catalog repository is mocked/unavailable
            }
        }
        List<Document> coverPreview = chunks.stream()
                .limit(8)
                .map(c -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("chunk_index", c.index());
                    if (c.unitNumber() > 0) m.put("page", c.unitNumber());
                    if (c.unitLabel() != null && !c.unitLabel().isBlank()) m.put("unit_label", c.unitLabel());
                    return new Document("cover-" + c.index(),
                            CatalogExtractor.repairHeader(doc.getOriginalFilename(), c.text()), m);
                })
                .toList();
        long safeId = doc.getId() != null ? doc.getId() : 0L;
        return CatalogExtractor.extract(safeId, doc.getOriginalFilename(), chunks.size(), coverPreview);
    }

    /**
     * Formats the one-line contextual chunk header {@code [<type label> <number> | <subject> | <section_path>]}
     * prepended to prose chunks before embedding (Phase R1.3).
     */
    static String buildChunkContextHeader(com.hnp.privatechatbot.dto.CatalogEntry entry,
                                          String filename,
                                          String sectionPath) {
        List<String> segments = new ArrayList<>(3);
        if (entry != null) {
            String typeLabel = CatalogExtractor.typeName(entry.type());
            String identity = (entry.number() != null && !entry.number().isBlank())
                    ? entry.number().strip()
                    : safeTruncate(entry.title() != null ? entry.title().strip() : "", 60);
            String head = (typeLabel + " " + identity).strip();
            if (!head.isEmpty()) {
                segments.add(head);
            }
            if (entry.subject() != null && !entry.subject().isBlank()) {
                segments.add(safeTruncate(entry.subject().replaceAll("\\s+", " ").strip(), 80));
            }
        } else if (filename != null && !filename.isBlank()) {
            segments.add("سند " + safeTruncate(filename.replaceFirst("\\.[a-zA-Z0-9]+$", ""), 60));
        }
        if (sectionPath != null && !sectionPath.isBlank()) {
            segments.add(sectionPath.strip());
        }
        return segments.isEmpty() ? "" : "[" + String.join(" | ", segments) + "]";
    }
}
