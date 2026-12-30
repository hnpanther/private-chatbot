package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.dto.ExternalDocumentIngestRequest;
import com.hnp.privatechatbot.dto.ExternalDocumentIngestResponse;
import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.entity.KnowledgeDocument;
import com.hnp.privatechatbot.repository.ChatBotRepository;
import com.hnp.privatechatbot.repository.KnowledgeDocumentRepository;
import com.hnp.privatechatbot.service.tika.PersianTextNormalizer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Handles external machine-to-machine ingestion, inspection, and deletion of files and
 * pre-computed vector embeddings via {@code /api/v1/external/documents}.
 *
 * <p>Supported workflows:
 * <ol>
 *   <li><b>File + Pre-Embedded Chunks:</b> Stores the physical file in {@code data/}, writes all
 *       pre-computed embeddings directly into PostgreSQL {@code vector_store} via {@link PgVectorJdbcChunkStore},
 *       links them to a {@link KnowledgeDocument} row, and returns {@code documentId}.</li>
 *   <li><b>JSON Pre-Embedded Chunks Only (or Base64 File):</b> Writes pre-computed embeddings into
 *       {@code vector_store} (optionally decoding {@code fileBase64} onto {@code data/}) and returns {@code documentId}.</li>
 *   <li><b>Chunks Without Pre-Computed Embeddings:</b> Embeds the text chunks via the application's
 *       configured {@link VectorStore} and returns {@code documentId}.</li>
 *   <li><b>Raw File Without Chunks:</b> Stores the file in {@code data/} and enqueues it in the sequential
 *       Apache Tika + RAG worker queue ({@code status = QUEUED}), returning {@code documentId}.</li>
 *   <li><b>Delete by {@code documentId}:</b> Removes all chunk UUIDs from {@code vector_store}, deletes
 *       the stored file from {@code data/}, and removes the {@link KnowledgeDocument} record.</li>
 * </ol>
 */
@Service
@Slf4j
public class ExternalVectorIngestionService {

    /** Marker prefix used on {@code storedPath} when an external caller sends pre-embedded chunks without a binary file. */
    public static final String EXTERNAL_VIRTUAL_PATH_PREFIX = "external://";

    @Autowired
    private DocumentCatalogService catalog;

    @Autowired
    private org.springframework.context.ApplicationEventPublisher events;

    @Autowired(required = false)
    private com.hnp.privatechatbot.repository.DocumentJobRepository jobs;

    @Autowired(required = false)
    private ObjectProvider<org.springframework.ai.embedding.EmbeddingModel> embeddingModels;

    /** Absent in unit tests without a database. */
    @Autowired(required = false)
    private org.springframework.transaction.support.TransactionTemplate transaction;

    /** Limits of one request. Larger documents belong in the ordinary upload, which works in the background. */
    static final int MAX_CHUNKS = 5_000;
    static final int MAX_CHUNK_CHARS = 20_000;
    static final long MAX_TOTAL_TEXT_CHARS = 10_000_000L;
    static final long MAX_DECODED_FILE_BYTES = 50L * 1024L * 1024L;
    static final int MAX_CHUNK_METADATA_KEYS = 32;
    static final int MAX_CHUNK_METADATA_CHARS = 8_192;
    private static final int MAX_PAGE_SIZE = 500;
    private static final int EMBEDDING_BATCH = 32;
    private final java.util.concurrent.Semaphore ingestConcurrency = new java.util.concurrent.Semaphore(4);

    private final KnowledgeDocumentRepository documentRepository;
    private final ChatBotRepository chatBotRepository;
    private final DocumentStorageService storageService;
    private final KnowledgeDocumentService knowledgeDocumentService;
    private final PgVectorJdbcChunkStore jdbcChunkStore;
    private final VectorStore vectorStore;

    @Autowired
    public ExternalVectorIngestionService(KnowledgeDocumentRepository documentRepository,
                                          ChatBotRepository chatBotRepository,
                                          DocumentStorageService storageService,
                                          KnowledgeDocumentService knowledgeDocumentService,
                                          PgVectorJdbcChunkStore jdbcChunkStore,
                                          ObjectProvider<VectorStore> vectorStoreProvider) {
        this(documentRepository, chatBotRepository, storageService, knowledgeDocumentService,
                jdbcChunkStore, vectorStoreProvider != null ? vectorStoreProvider.getIfAvailable() : null);
    }

    public ExternalVectorIngestionService(KnowledgeDocumentRepository documentRepository,
                                          ChatBotRepository chatBotRepository,
                                          DocumentStorageService storageService,
                                          KnowledgeDocumentService knowledgeDocumentService,
                                          PgVectorJdbcChunkStore jdbcChunkStore,
                                          VectorStore vectorStore) {
        this.documentRepository = documentRepository;
        this.chatBotRepository = chatBotRepository;
        this.storageService = storageService;
        this.knowledgeDocumentService = knowledgeDocumentService;
        this.jdbcChunkStore = jdbcChunkStore;
        this.vectorStore = vectorStore;
    }

    /**
     * Ingests an optional binary file + optional pre-chunked / pre-embedded payload and returns
     * the assigned {@code documentId} for future tracking and deletion. The file and the missing embeddings are
     * finished before the database transaction starts, so no connection waits for a storage or model server.
     */
    public ExternalDocumentIngestResponse ingest(MultipartFile multipartFile,
                                                 ExternalDocumentIngestRequest request,
                                                 String actorPrincipal) throws IOException {
        return ingest(multipartFile, request, actorPrincipal, null);
    }

    /**
     * Scoped ingestion honoring API key provenance, chatbot allowlists (A09), aggregate payload limits (A30),
     * and durable external-tag persistence (A29).
     */
    public ExternalDocumentIngestResponse ingest(MultipartFile multipartFile,
                                                 ExternalDocumentIngestRequest request,
                                                 String actorPrincipal,
                                                 com.hnp.privatechatbot.security.ApiKeyAuthenticationFilter.ApiKeyPrincipal key)
            throws IOException {
        if (!ingestConcurrency.tryAcquire()) {
            throw new IllegalArgumentException("Too many concurrent external ingestion requests; retry shortly");
        }
        try {
            return ingestInternal(multipartFile, request, actorPrincipal, key);
        } finally {
            ingestConcurrency.release();
        }
    }

    private ExternalDocumentIngestResponse ingestInternal(MultipartFile multipartFile,
                                                          ExternalDocumentIngestRequest request,
                                                          String actorPrincipal,
                                                          com.hnp.privatechatbot.security.ApiKeyAuthenticationFilter.ApiKeyPrincipal key)
            throws IOException {
        ExternalDocumentIngestRequest req = request != null ? request : new ExternalDocumentIngestRequest();

        boolean hasMultipartFile = multipartFile != null && !multipartFile.isEmpty();
        boolean hasBase64File = !hasMultipartFile && req.getFileBase64() != null && !req.getFileBase64().isBlank();
        boolean hasChunks = req.getChunks() != null && !req.getChunks().isEmpty();

        if (!hasMultipartFile && !hasBase64File && !hasChunks) {
            throw new IllegalArgumentException(
                    "Either an uploaded 'file' (or 'fileBase64') or non-empty 'chunks' must be provided");
        }

        if (hasMultipartFile && multipartFile.getSize() > MAX_DECODED_FILE_BYTES) {
            throw new IllegalArgumentException("Uploaded file exceeds the 50 MB external API limit");
        }
        if (hasBase64File) {
            String trimmedB64 = req.getFileBase64().trim();
            long estimatedDecoded = (trimmedB64.length() * 3L) / 4L;
            if (estimatedDecoded > MAX_DECODED_FILE_BYTES) {
                throw new IllegalArgumentException("Decoded fileBase64 payload exceeds the 50 MB external API limit");
            }
        }

        if (hasChunks) {
            validateChunks(req.getChunks());
        }

        // Resolve target chatbots and scope
        Set<ChatBot> assignedBots = resolveChatBots(req.getChatbotIds());
        Set<String> extraTags = sanitizeTags(req.getChatbotTags());
        boolean globalScope = determineGlobalScope(req.getGlobalScope(), assignedBots, extraTags);

        // Enforce per-key chatbot allowlist when configured (A09).
        if (key != null && !key.isAdminScope() && key.allowedChatbotIds() != null && !key.allowedChatbotIds().isEmpty()) {
            if (globalScope) {
                throw new SecurityException("API key is restricted to specific chatbots and cannot ingest GLOBAL documents");
            }
            if (assignedBots.isEmpty() || assignedBots.stream().anyMatch(b -> !key.allowedChatbotIds().contains(b.getId()))) {
                throw new SecurityException("API key is not permitted to ingest into one or more requested chatbotIds");
            }
        }

        // 1. Store physical file in data/ if supplied
        DocumentStorageService.StoredFile storedFile = null;
        if (hasMultipartFile) {
            String desiredName = (req.getFilename() != null && !req.getFilename().isBlank())
                    ? req.getFilename()
                    : multipartFile.getOriginalFilename();
            try (InputStream in = multipartFile.getInputStream()) {
                storedFile = storageService.store(desiredName, in);
            }
        } else if (hasBase64File) {
            byte[] decoded = Base64.getDecoder().decode(req.getFileBase64().trim());
            if (decoded.length > MAX_DECODED_FILE_BYTES) {
                throw new IllegalArgumentException("Decoded fileBase64 payload exceeds the 50 MB external API limit");
            }
            String desiredName = (req.getFilename() != null && !req.getFilename().isBlank())
                    ? req.getFilename()
                    : "external-document.bin";
            storedFile = storageService.store(desiredName, new ByteArrayInputStream(decoded));
        }

        DocumentStorageService.StoredFile file = storedFile;
        Long apiKeyId = key != null ? key.id() : null;
        try {
            Map<Integer, List<Double>> embeddings = hasChunks ? embedMissing(req.getChunks()) : Map.of();
            return transaction == null
                    ? register(req, file, assignedBots, extraTags, globalScope, multipartFile, embeddings, actorPrincipal, apiKeyId)
                    : transaction.execute(status -> register(
                            req, file, assignedBots, extraTags, globalScope, multipartFile, embeddings, actorPrincipal, apiKeyId));
        } catch (RuntimeException ex) {
            if (file != null) {
                storageService.deleteQuietly(file.storedRelativePath());
            }
            throw ex;
        }
    }

    /** Refuses the complete request before anything is stored (A30). */
    private void validateChunks(List<ExternalDocumentIngestRequest.ChunkPayload> chunks) {
        if (chunks.size() > MAX_CHUNKS) {
            throw new IllegalArgumentException("At most " + MAX_CHUNKS + " chunks are accepted for one document");
        }
        long aggregateChars = 0L;
        for (int i = 0; i < chunks.size(); i++) {
            var chunk = chunks.get(i);
            if (chunk == null || chunk.getContent() == null || chunk.getContent().isBlank()) {
                throw new IllegalArgumentException("Chunk at index " + i + " has empty 'content'");
            }
            int len = chunk.getContent().length();
            if (len > MAX_CHUNK_CHARS) {
                throw new IllegalArgumentException("Chunk at index " + i + " is longer than " + MAX_CHUNK_CHARS + " characters");
            }
            aggregateChars += len;
            if (aggregateChars > MAX_TOTAL_TEXT_CHARS) {
                throw new IllegalArgumentException("Aggregate chunk text exceeds maximum allowed limit");
            }
            if (chunk.getMetadata() != null) {
                if (chunk.getMetadata().size() > MAX_CHUNK_METADATA_KEYS) {
                    throw new IllegalArgumentException("Chunk at index " + i + " exceeds maximum metadata key count");
                }
                int metaChars = 0;
                for (Map.Entry<String, Object> entry : chunk.getMetadata().entrySet()) {
                    metaChars += (entry.getKey() == null ? 0 : entry.getKey().length())
                            + (entry.getValue() == null ? 0 : String.valueOf(entry.getValue()).length());
                }
                if (metaChars > MAX_CHUNK_METADATA_CHARS) {
                    throw new IllegalArgumentException("Chunk at index " + i + " exceeds maximum metadata size");
                }
            }
            if (chunk.getEmbedding() != null && !chunk.getEmbedding().isEmpty()) {
                jdbcChunkStore.validateEmbedding(chunk.getEmbedding(), i);
            }
        }
    }

    /** Embeds the chunks that came without a vector. Empty when this server has no embedding model. */
    private Map<Integer, List<Double>> embedMissing(List<ExternalDocumentIngestRequest.ChunkPayload> chunks) {
        var model = embeddingModels == null ? null : embeddingModels.getIfAvailable();
        if (model == null) {
            return Map.of();
        }
        List<Integer> missing = new ArrayList<>();
        for (int i = 0; i < chunks.size(); i++) {
            if (chunks.get(i).getEmbedding() == null || chunks.get(i).getEmbedding().isEmpty()) missing.add(i);
        }
        Map<Integer, List<Double>> result = new HashMap<>();
        for (int from = 0; from < missing.size(); from += EMBEDDING_BATCH) {
            List<Integer> batch = missing.subList(from, Math.min(missing.size(), from + EMBEDDING_BATCH));
            List<float[]> vectors = model.embed(batch.stream()
                    .map(i -> PersianTextNormalizer.normalize(chunks.get(i).getContent())).toList());
            if (vectors.size() != batch.size()) {
                throw new IllegalStateException("Incomplete embedding batch");
            }
            for (int k = 0; k < batch.size(); k++) {
                List<Double> values = new ArrayList<>(vectors.get(k).length);
                for (float value : vectors.get(k)) values.add((double) value);
                jdbcChunkStore.validateEmbedding(values, batch.get(k));
                result.put(batch.get(k), values);
            }
        }
        return result;
    }

    /** Writes the document row and its passages in one transaction. */
    private ExternalDocumentIngestResponse register(ExternalDocumentIngestRequest req,
                                                    DocumentStorageService.StoredFile storedFile,
                                                    Set<ChatBot> assignedBots, Set<String> extraTags, boolean globalScope,
                                                    MultipartFile multipartFile, Map<Integer, List<Double>> embeddings,
                                                    String actorPrincipal, Long apiKeyId) {
        boolean hasMultipartFile = multipartFile != null && !multipartFile.isEmpty();
        boolean hasChunks = req.getChunks() != null && !req.getChunks().isEmpty();
        String effectiveFilename;
        if (storedFile != null) {
            effectiveFilename = storedFile.originalFilename();
        } else if (req.getFilename() != null && !req.getFilename().isBlank()) {
            effectiveFilename = DocumentStorageService.sanitizeFilename(req.getFilename());
        } else {
            throw new IllegalArgumentException("'filename' is required when no binary file is attached");
        }

        // 2. Create KnowledgeDocument record first so we have its generated database ID for chunk metadata
        KnowledgeDocument doc = new KnowledgeDocument();
        doc.setOriginalFilename(effectiveFilename);
        doc.setStoredPath(storedFile != null
                ? storedFile.storedRelativePath()
                : EXTERNAL_VIRTUAL_PATH_PREFIX + UUID.randomUUID() + "/" + effectiveFilename);
        doc.setContentType(req.getContentType() != null
                ? req.getContentType()
                : (hasMultipartFile ? multipartFile.getContentType() : "application/octet-stream"));
        doc.setFileExtension(storedFile != null
                ? storedFile.extension()
                : DocumentStorageService.extractExtension(effectiveFilename));
        doc.setFileSize(storedFile != null ? storedFile.sizeBytes() : 0L);
        doc.setSha256(storedFile != null ? storedFile.sha256Hex() : computeTextSha256(req.getChunks()));
        doc.setGlobalScope(globalScope);
        doc.setAssignedChatBots(new HashSet<>(assignedBots));
        if (!assignedBots.isEmpty()) {
            doc.setDepartment(assignedBots.iterator().next().getDepartment());
        }
        doc.setUploadedBy(actorPrincipal != null ? actorPrincipal : "external-api");
        doc.setCreatedByApiKeyId(apiKeyId);
        if (!extraTags.isEmpty()) {
            doc.setExternalTags(String.join(",", extraTags));
        }

        // Case A: Raw file uploaded without chunks -> queue for sequential Apache Tika extraction + embedding
        if (!hasChunks) {
            doc.setStatus(KnowledgeDocument.Status.QUEUED);
            KnowledgeDocument queued = documentRepository.save(doc);
            knowledgeDocumentService.triggerReindex(queued.getId(), null, true);
            return toResponse(queued, storedFile != null, extraTags, Collections.emptyList());
        }

        // Case B: Chunks supplied (with pre-computed embeddings and/or text to embed)
        doc.setStatus(KnowledgeDocument.Status.EMBEDDING);
        KnowledgeDocument savedDoc = documentRepository.save(doc);

        List<PgVectorJdbcChunkStore.VectorRow> preEmbeddedRows = new ArrayList<>();
        List<Document> cover = new ArrayList<>();
        List<Document> unembeddedSpringDocs = new ArrayList<>();
        List<String> chunkIds = new ArrayList<>(req.getChunks().size());
        long totalChars = 0L;
        int maxPage = 0;

        Map<String, Object> baseScopeMeta = buildScopeMetadata(savedDoc, extraTags);

        for (int i = 0; i < req.getChunks().size(); i++) {
            ExternalDocumentIngestRequest.ChunkPayload chunk = req.getChunks().get(i);
            String normalizedText = PersianTextNormalizer.normalize(chunk.getContent());
            totalChars += normalizedText.length();

            String uuid = UUID.nameUUIDFromBytes(
                    ("ext:" + savedDoc.getId() + ":" + savedDoc.getSha256() + ":" + i)
                            .getBytes(StandardCharsets.UTF_8)
            ).toString();

            Map<String, Object> meta = new LinkedHashMap<>();
            if (chunk.getMetadata() != null) {
                meta.putAll(chunk.getMetadata());
                meta.keySet().removeIf(key -> key == null || RESERVED_METADATA.contains(key.strip().toLowerCase(java.util.Locale.ROOT)));
            }
            meta.putAll(baseScopeMeta);
            meta.put("document_id", savedDoc.getId());
            meta.put("source", savedDoc.getOriginalFilename());
            meta.put("chunk_index", i);
            if (chunk.getPage() != null && chunk.getPage() > 0) {
                meta.put("page", chunk.getPage());
                maxPage = Math.max(maxPage, chunk.getPage());
            }
            if (chunk.getUnitLabel() != null && !chunk.getUnitLabel().isBlank()) {
                meta.put("unit_label", chunk.getUnitLabel().trim());
            }

            if (i < 8) cover.add(new Document(uuid, normalizedText, meta));
            List<Double> vector = chunk.getEmbedding() != null && !chunk.getEmbedding().isEmpty()
                    ? chunk.getEmbedding() : embeddings.get(i);
            if (vector != null) {
                preEmbeddedRows.add(new PgVectorJdbcChunkStore.VectorRow(uuid, normalizedText, meta, vector));
            } else {
                unembeddedSpringDocs.add(new Document(uuid, normalizedText, meta));
            }
            chunkIds.add(uuid);
        }

        if (!preEmbeddedRows.isEmpty()) {
            jdbcChunkStore.upsertPreEmbeddedRows(preEmbeddedRows);
        }
        if (!unembeddedSpringDocs.isEmpty()) {
            if (vectorStore == null) {
                throw new IllegalStateException(
                        "Server VectorStore is unavailable to embed chunks without pre-computed 'embedding' arrays");
            }
            vectorStore.add(unembeddedSpringDocs);
        }

        savedDoc.setStatus(KnowledgeDocument.Status.INDEXED);
        savedDoc.setChunkCount(chunkIds.size());
        savedDoc.setPageCount(maxPage);
        savedDoc.setExtractedChars(totalChars);
        savedDoc.setVectorChunkIds(String.join(",", chunkIds));
        savedDoc.setIndexedAt(LocalDateTime.now());
        KnowledgeDocument finalized = documentRepository.save(savedDoc);
        if (catalog != null) {
            documentRepository.flush();
            catalog.indexed(finalized, cover);
        }

        log.info("External API ingested document id={}, file='{}', fileStored={}, preEmbeddedChunks={}, serverEmbeddedChunks={}",
                finalized.getId(), finalized.getOriginalFilename(), storedFile != null,
                preEmbeddedRows.size(), unembeddedSpringDocs.size());

        return toResponse(finalized, storedFile != null, extraTags, chunkIds);
    }

    /** Lists documents for external API inspection, newest first. */
    @Transactional(readOnly = true)
    public List<ExternalDocumentIngestResponse> listDocuments(int page, int size) {
        return listDocuments(page, size, null);
    }

    /** Lists documents visible to {@code key}: own ingested records, or all documents for ADMIN-scoped keys (A09). */
    @Transactional(readOnly = true)
    public List<ExternalDocumentIngestResponse> listDocuments(
            int page, int size,
            com.hnp.privatechatbot.security.ApiKeyAuthenticationFilter.ApiKeyPrincipal key) {
        boolean filterByOwner = key != null && !key.isAdminScope();
        return documentRepository.findAll(org.springframework.data.domain.PageRequest.of(Math.max(0, page),
                        Math.clamp(size, 1, MAX_PAGE_SIZE), org.springframework.data.domain.Sort.by(
                                org.springframework.data.domain.Sort.Direction.DESC, "createdAt", "id"))).stream()
                .filter(d -> !filterByOwner || (key.id() != null && key.id().equals(d.getCreatedByApiKeyId())))
                .map(d -> toResponse(d, isPhysicalFile(d.getStoredPath()), parseStoredTags(d), parseChunkIds(d)))
                .toList();
    }

    /** Fetches metadata and chunk IDs for a single document by ID. */
    @Transactional(readOnly = true)
    public ExternalDocumentIngestResponse getDocument(Long documentId) {
        return getDocument(documentId, null);
    }

    /** Fetches metadata and chunk IDs after verifying API key provenance (A09). */
    @Transactional(readOnly = true)
    public ExternalDocumentIngestResponse getDocument(
            Long documentId,
            com.hnp.privatechatbot.security.ApiKeyAuthenticationFilter.ApiKeyPrincipal key) {
        KnowledgeDocument doc = documentRepository.findById(documentId)
                .orElseThrow(() -> new NoSuchElementException("Document not found with id=" + documentId));
        requireDocumentOwnership(doc, key);
        return toResponse(doc, isPhysicalFile(doc.getStoredPath()), parseStoredTags(doc), parseChunkIds(doc));
    }

    /**
     * Deletes a document by ID (unscoped internal helper).
     */
    @Transactional
    public int deleteDocumentById(Long documentId) {
        return deleteDocumentById(documentId, null);
    }

    /**
     * Deletes a document by ID after enforcing API key provenance so integrations cannot delete native
     * UI documents or another integration's records unless granted explicit {@code ADMIN} scope (A09).
     */
    @Transactional
    public int deleteDocumentById(
            Long documentId,
            com.hnp.privatechatbot.security.ApiKeyAuthenticationFilter.ApiKeyPrincipal key) {
        if (jobs != null) {
            try {
                // The same order as a running index job, which would otherwise publish passages after the deletion.
                jobs.lockDocument(documentId);
            } catch (com.hnp.privatechatbot.repository.DocumentJobRepository.Revoked missing) {
                throw new NoSuchElementException("Document not found with id=" + documentId);
            }
        }
        KnowledgeDocument doc = documentRepository.findById(documentId)
                .orElseThrow(() -> new NoSuchElementException("Document not found with id=" + documentId));
        requireDocumentOwnership(doc, key);

        List<String> chunkIds = parseChunkIds(doc);
        // A failure rolls everything back. Otherwise passages without a document would stay searchable.
        if (!chunkIds.isEmpty() && vectorStore != null) {
            vectorStore.delete(chunkIds);
        } else {
            jdbcChunkStore.deleteByIds(chunkIds);
        }

        if (isPhysicalFile(doc.getStoredPath())) {
            storageService.deleteAfterCommit(doc.getStoredPath());
        }

        documentRepository.delete(doc);
        if (events != null) events.publishEvent(new DocumentValidityService.CatalogChanged());
        log.info("External API deleted document id={}, file='{}', deletedChunks={}",
                documentId, doc.getOriginalFilename(), chunkIds.size());
        return chunkIds.size();
    }

    private static void requireDocumentOwnership(
            KnowledgeDocument doc,
            com.hnp.privatechatbot.security.ApiKeyAuthenticationFilter.ApiKeyPrincipal key) {
        if (key == null || key.isAdminScope()) {
            return;
        }
        if (doc.getCreatedByApiKeyId() == null || !doc.getCreatedByApiKeyId().equals(key.id())) {
            throw new SecurityException("This API key can only inspect or delete documents it created");
        }
    }

    private static Set<String> parseStoredTags(KnowledgeDocument doc) {
        if (doc.getExternalTags() == null || doc.getExternalTags().isBlank()) {
            return Collections.emptySet();
        }
        return Arrays.stream(doc.getExternalTags().split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    /** Keys that decide where a passage is used or what a citation shows. Only this application writes them. */
    static final Set<String> RESERVED_METADATA = Set.of("document_scope", "assigned_chatbot_ids", "chatbot_id", "document_id",
            "source", "chunk_index", "validity", "revision", "page", "page_end", "unit_label", "section_path",
            "context_header", "sheet_header");

    // ── Helpers ───────────────────────────────────────────────────────────────

    private Set<ChatBot> resolveChatBots(List<Long> chatbotIds) {
        if (chatbotIds == null || chatbotIds.isEmpty()) {
            return Collections.emptySet();
        }
        List<ChatBot> found = chatBotRepository.findAllById(chatbotIds);
        if (found.size() != new HashSet<>(chatbotIds).size()) {
            throw new IllegalArgumentException("One or more chatbotIds do not exist");
        }
        return new HashSet<>(found);
    }

    private Set<String> sanitizeTags(List<String> rawTags) {
        if (rawTags == null || rawTags.isEmpty()) {
            return Collections.emptySet();
        }
        Set<String> tags = new LinkedHashSet<>();
        for (String t : rawTags) {
            if (t != null) {
                for (String piece : t.split(",")) {
                    String trimmed = piece.trim();
                    if (!trimmed.isEmpty()) {
                        tags.add(trimmed);
                    }
                }
            }
        }
        return tags;
    }

    private boolean determineGlobalScope(Boolean explicitGlobal, Set<ChatBot> bots, Set<String> tags) {
        if (explicitGlobal != null) {
            if (!explicitGlobal && bots.isEmpty() && tags.isEmpty()) {
                throw new IllegalArgumentException(
                        "When globalScope=false, specify at least one chatbotId or chatbotTag");
            }
            return explicitGlobal;
        }
        return bots.isEmpty() && tags.isEmpty();
    }

    private Map<String, Object> buildScopeMetadata(KnowledgeDocument doc, Set<String> extraTags) {
        Map<String, Object> meta = new LinkedHashMap<>();
        if (doc.isGlobalScope()) {
            meta.put("document_scope", "GLOBAL");
        } else {
            meta.put("document_scope", "SCOPED");
            if (!doc.getAssignedChatBots().isEmpty()) {
                String ids = doc.getAssignedChatBots().stream()
                        .map(ChatBot::getId)
                        .filter(Objects::nonNull)
                        .sorted()
                        .map(String::valueOf)
                        .collect(Collectors.joining(","));
                meta.put("assigned_chatbot_ids", ids);
            }
            Set<String> allTags = new LinkedHashSet<>(extraTags);
            for (ChatBot bot : doc.getAssignedChatBots()) {
                if (bot.getRagFilterKey() != null && !bot.getRagFilterKey().isBlank()) {
                    Arrays.stream(bot.getRagFilterKey().split(","))
                            .map(String::trim)
                            .filter(s -> !s.isEmpty())
                            .forEach(allTags::add);
                }
            }
            if (!allTags.isEmpty()) {
                meta.put("chatbot_id", String.join(",", allTags));
            }
        }
        return meta;
    }

    private static boolean isPhysicalFile(String storedPath) {
        return storedPath != null && !storedPath.isBlank() && !storedPath.startsWith(EXTERNAL_VIRTUAL_PATH_PREFIX);
    }

    private static List<String> parseChunkIds(KnowledgeDocument doc) {
        if (doc.getVectorChunkIds() == null || doc.getVectorChunkIds().isBlank()) {
            return Collections.emptyList();
        }
        return Arrays.stream(doc.getVectorChunkIds().split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
    }

    private static String computeTextSha256(List<ExternalDocumentIngestRequest.ChunkPayload> chunks) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            if (chunks != null) {
                for (var c : chunks) {
                    if (c != null && c.getContent() != null) {
                        md.update(c.getContent().getBytes(StandardCharsets.UTF_8));
                    }
                }
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (Exception e) {
            return "";
        }
    }

    private ExternalDocumentIngestResponse toResponse(KnowledgeDocument doc,
                                                      boolean fileStored,
                                                      Set<String> extraTags,
                                                      List<String> chunkIds) {
        List<Long> botIds = doc.getAssignedChatBots().stream()
                .map(ChatBot::getId)
                .filter(Objects::nonNull)
                .sorted()
                .toList();
        return ExternalDocumentIngestResponse.builder()
                .success(true)
                .documentId(doc.getId())
                .filename(doc.getOriginalFilename())
                .fileStored(fileStored)
                .fileSize(doc.getFileSize())
                .sha256(doc.getSha256())
                .status(doc.getStatus().name())
                .globalScope(doc.isGlobalScope())
                .assignedChatbotIds(botIds)
                .chatbotTags(List.copyOf(extraTags))
                .chunkCount(doc.getChunkCount())
                .chunkIds(chunkIds)
                .build();
    }
}
