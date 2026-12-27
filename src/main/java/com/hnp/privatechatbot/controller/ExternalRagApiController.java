package com.hnp.privatechatbot.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hnp.privatechatbot.dto.ExternalDocumentIngestRequest;
import com.hnp.privatechatbot.dto.ExternalDocumentIngestResponse;
import com.hnp.privatechatbot.service.ExternalVectorIngestionService;
import com.hnp.privatechatbot.service.PgVectorJdbcChunkStore;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

/**
 * External machine-to-machine REST API ({@code /api/v1/external}) protected by {@code ApiKeyAuthenticationFilter}
 * ({@code Authorization: Bearer pck_...} or {@code X-API-Key: pck_...}).
 *
 * <p>Allows external OCR / chunking / embedding pipelines to upload raw files alongside pre-computed
 * {@code pgVector} embeddings, receive a persistent {@code documentId}, inspect documents, and cleanly
 * delete both the file and all associated vector rows using that {@code documentId}.
 */
@RestController
@RequestMapping("/api/v1/external")
@RequiredArgsConstructor
@Slf4j
public class ExternalRagApiController {

    private final ExternalVectorIngestionService ingestionService;
    private final PgVectorJdbcChunkStore jdbcChunkStore;
    private final ObjectMapper objectMapper = new ObjectMapper();

    /** Connectivity and API key verification probe returning expected pgVector dimensions. */
    @GetMapping("/health")
    public ResponseEntity<Map<String, Object>> health(Authentication authentication) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("service", "private-chatbot-external-rag-api");
        body.put("pgvectorDimensions", jdbcChunkStore.getExpectedDimensions());
        body.put("principal", authentication != null ? authentication.getName() : "anonymous");
        return ResponseEntity.ok(body);
    }

    /**
     * Multipart ingestion endpoint supporting a binary {@code file} part + a {@code payload} JSON part
     * (containing pre-computed {@code chunks} &amp; {@code embedding} arrays, {@code chatbotIds}, {@code chatbotTags}, etc.).
     */
    @PostMapping(value = "/documents", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<ExternalDocumentIngestResponse> ingestMultipart(
            @RequestPart(value = "file", required = false) MultipartFile file,
            @RequestPart(value = "payload", required = false) String payloadJson,
            @RequestParam(value = "globalScope", required = false) Boolean globalScopeParam,
            @RequestParam(value = "chatbotIds", required = false) List<Long> chatbotIdsParam,
            @RequestParam(value = "chatbotTags", required = false) List<String> chatbotTagsParam,
            Authentication authentication) {
        try {
            ExternalDocumentIngestRequest req = (payloadJson != null && !payloadJson.isBlank())
                    ? objectMapper.readValue(payloadJson, ExternalDocumentIngestRequest.class)
                    : new ExternalDocumentIngestRequest();

            if (req.getGlobalScope() == null && globalScopeParam != null) {
                req.setGlobalScope(globalScopeParam);
            }
            if ((req.getChatbotIds() == null || req.getChatbotIds().isEmpty()) && chatbotIdsParam != null) {
                req.setChatbotIds(chatbotIdsParam);
            }
            if ((req.getChatbotTags() == null || req.getChatbotTags().isEmpty()) && chatbotTagsParam != null) {
                req.setChatbotTags(chatbotTagsParam);
            }

            String actor = authentication != null ? authentication.getName() : "external-api";
            ExternalDocumentIngestResponse res = ingestionService.ingest(file, req, actor);
            HttpStatus status = "QUEUED".equals(res.getStatus()) ? HttpStatus.ACCEPTED : HttpStatus.CREATED;
            return ResponseEntity.status(status).body(res);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(
                    ExternalDocumentIngestResponse.builder().success(false).error(e.getMessage()).build());
        } catch (Exception e) {
            log.error("External multipart ingestion failed: {}", e.getMessage(), e);
            return ResponseEntity.internalServerError().body(
                    ExternalDocumentIngestResponse.builder().success(false).error("The document could not be stored. See the server log").build());
        }
    }

    /**
     * Pure JSON ingestion endpoint accepting pre-embedded chunks (and optional {@code fileBase64}).
     */
    @PostMapping(value = {"/documents", "/documents/json"}, consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ExternalDocumentIngestResponse> ingestJson(
            @RequestBody ExternalDocumentIngestRequest request,
            Authentication authentication) {
        try {
            String actor = authentication != null ? authentication.getName() : "external-api";
            ExternalDocumentIngestResponse res = ingestionService.ingest(null, request, actor);
            return ResponseEntity.status(HttpStatus.CREATED).body(res);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(
                    ExternalDocumentIngestResponse.builder().success(false).error(e.getMessage()).build());
        } catch (Exception e) {
            log.error("External JSON ingestion failed: {}", e.getMessage(), e);
            return ResponseEntity.internalServerError().body(
                    ExternalDocumentIngestResponse.builder().success(false).error("The document could not be stored. See the server log").build());
        }
    }

    /** Lists the documents of the knowledge base, newest first, at most 500 for each page. */
    @GetMapping("/documents")
    public ResponseEntity<List<ExternalDocumentIngestResponse>> listDocuments(
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "100") int size) {
        return ResponseEntity.ok(ingestionService.listDocuments(page, size));
    }

    /** Retrieves details of a single ingested document by its {@code documentId}. */
    @GetMapping("/documents/{id}")
    public ResponseEntity<ExternalDocumentIngestResponse> getDocument(@PathVariable Long id) {
        try {
            return ResponseEntity.ok(ingestionService.getDocument(id));
        } catch (NoSuchElementException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(
                    ExternalDocumentIngestResponse.builder().success(false).error(e.getMessage()).build());
        }
    }

    /**
     * Deletes a document by {@code documentId}, removing all of its vector chunks from {@code vector_store},
     * deleting its physical file from {@code data/} (if stored), and removing its database row.
     */
    @DeleteMapping("/documents/{id}")
    public ResponseEntity<Map<String, Object>> deleteDocument(@PathVariable Long id) {
        try {
            int deletedChunks = ingestionService.deleteDocumentById(id);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("success", true);
            body.put("deletedDocumentId", id);
            body.put("deletedChunks", deletedChunks);
            return ResponseEntity.ok(body);
        } catch (NoSuchElementException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of(
                    "success", false,
                    "error", e.getMessage()
            ));
        }
    }
}
