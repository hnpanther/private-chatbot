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
     * the assigned {@code documentId} for future tracking and deletion.
     */
    @Transactional
    public ExternalDocumentIngestResponse ingest(MultipartFile multipartFile,
                                                 ExternalDocumentIngestRequest request,
                                                 String actorPrincipal) throws IOException {
        ExternalDocumentIngestRequest req = request != null ? request : new ExternalDocumentIngestRequest();

        boolean hasMultipartFile = multipartFile != null && !multipartFile.isEmpty();
        boolean hasBase64File = !hasMultipartFile && req.getFileBase64() != null && !req.getFileBase64().isBlank();
        boolean hasChunks = req.getChunks() != null && !req.getChunks().isEmpty();

        if (!hasMultipartFile && !hasBase64File && !hasChunks) {
            throw new IllegalArgumentException(
                    "Either an uploaded 'file' (or 'fileBase64') or non-empty 'chunks' must be provided");
        }

        // Resolve target chatbots and scope
        Set<ChatBot> assignedBots = resolveChatBots(req.getChatbotIds());
        Set<String> extraTags = sanitizeTags(req.getChatbotTags());
        boolean globalScope = determineGlobalScope(req.getGlobalScope(), assignedBots, extraTags);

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
            String desiredName = (req.getFilename() != null && !req.getFilename().isBlank())
                    ? req.getFilename()
                    : "external-document.bin";
            storedFile = storageService.store(desiredName, new ByteArrayInputStream(decoded));
        }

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
            if (chunk == null || chunk.getContent() == null || chunk.getContent().isBlank()) {
                throw new IllegalArgumentException("Chunk at index " + i + " has empty 'content'");
            }

            String normalizedText = PersianTextNormalizer.normalize(chunk.getContent());
            totalChars += normalizedText.length();

            String uuid = UUID.nameUUIDFromBytes(
                    ("ext:" + savedDoc.getId() + ":" + savedDoc.getSha256() + ":" + i)
                            .getBytes(StandardCharsets.UTF_8)
            ).toString();

            Map<String, Object> meta = new LinkedHashMap<>();
            if (chunk.getMetadata() != null) {
                meta.putAll(chunk.getMetadata());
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
            if (chunk.getEmbedding() != null && !chunk.getEmbedding().isEmpty()) {
                jdbcChunkStore.validateEmbedding(chunk.getEmbedding(), i);
                preEmbeddedRows.add(new PgVectorJdbcChunkStore.VectorRow(
                        uuid, normalizedText, meta, chunk.getEmbedding()));
            } else {
                unembeddedSpringDocs.add(new Document(uuid, normalizedText, meta));
            }
            chunkIds.add(uuid);
        }

        try {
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
        } catch (RuntimeException ex) {
            // Clean up stored disk file if vector insertion failed before transaction rollback
            if (storedFile != null) {
                storageService.deleteQuietly(storedFile.storedRelativePath());
            }
            throw ex;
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

    /** Lists all documents for external API inspection. */
    @Transactional(readOnly = true)
    public List<ExternalDocumentIngestResponse> listDocuments() {
        return documentRepository.findAllByOrderByCreatedAtDesc().stream()
                .map(d -> toResponse(d, isPhysicalFile(d.getStoredPath()), Collections.emptySet(), parseChunkIds(d)))
                .toList();
    }

    /** Fetches metadata and chunk IDs for a single document by ID. */
    @Transactional(readOnly = true)
    public ExternalDocumentIngestResponse getDocument(Long documentId) {
        KnowledgeDocument doc = documentRepository.findById(documentId)
                .orElseThrow(() -> new NoSuchElementException("Document not found with id=" + documentId));
        return toResponse(doc, isPhysicalFile(doc.getStoredPath()), Collections.emptySet(), parseChunkIds(doc));
    }

    /**
     * Deletes a document by ID: removes all vector chunks from {@code vector_store}, deletes any physical
     * file stored under {@code data/}, and deletes the {@link KnowledgeDocument} record.
     */
    @Transactional
    public int deleteDocumentById(Long documentId) {
        KnowledgeDocument doc = documentRepository.findById(documentId)
                .orElseThrow(() -> new NoSuchElementException("Document not found with id=" + documentId));

        List<String> chunkIds = parseChunkIds(doc);
        if (!chunkIds.isEmpty()) {
            try {
                jdbcChunkStore.deleteByIds(chunkIds);
            } catch (Exception e) {
                log.debug("JDBC vector_store delete skipped/failed for doc id={}: {}", documentId, e.getMessage());
            }
            if (vectorStore != null) {
                try {
                    vectorStore.delete(chunkIds);
                } catch (Exception e) {
                    log.debug("VectorStore.delete skipped/failed for doc id={}: {}", documentId, e.getMessage());
                }
            }
        }

        if (isPhysicalFile(doc.getStoredPath())) {
            storageService.deleteQuietly(doc.getStoredPath());
        }

        documentRepository.delete(doc);
        if (events != null) events.publishEvent(new DocumentValidityService.CatalogChanged());
        log.info("External API deleted document id={}, file='{}', deletedChunks={}",
                documentId, doc.getOriginalFilename(), chunkIds.size());
        return chunkIds.size();
    }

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
