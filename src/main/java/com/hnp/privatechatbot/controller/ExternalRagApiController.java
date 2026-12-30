package com.hnp.privatechatbot.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hnp.privatechatbot.dto.ExternalDocumentIngestRequest;
import com.hnp.privatechatbot.dto.ExternalDocumentIngestResponse;
import com.hnp.privatechatbot.security.ApiKeyAuthenticationFilter.ApiKeyPrincipal;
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
 * External machine-to-machine REST API ({@code /api/v1/external}) protected strictly by
 * stateless API-key authentication ({@code Authorization: Bearer pck_...} or {@code X-API-Key: pck_...}).
 *
 * <p>Enforces per-key capability scopes ({@code INGEST}, {@code READ}, {@code DELETE}, {@code ADMIN}),
 * optional chatbot allowlists, document provenance isolation (A09), and consistent HTTP 202 responses
 * for queued asynchronous uploads (A37).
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
     * Multipart ingestion endpoint supporting a binary {@code file} part + a {@code payload} JSON part.
     */
    @PostMapping(value = "/documents", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<ExternalDocumentIngestResponse> ingestMultipart(
            @RequestPart(value = "file", required = false) MultipartFile file,
            @RequestPart(value = "payload", required = false) String payloadJson,
            @RequestParam(value = "globalScope", required = false) Boolean globalScopeParam,
            @RequestParam(value = "chatbotIds", required = false) List<Long> chatbotIdsParam,
            @RequestParam(value = "chatbotTags", required = false) List<String> chatbotTagsParam,
            Authentication authentication) {
        ApiKeyPrincipal key = requireScope(authentication, "INGEST");
        if (key == null) {
            return forbiddenResponse("API key lacks INGEST scope");
        }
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

            ExternalDocumentIngestResponse res = ingestionService.ingest(file, req, key.toString(), key);
            HttpStatus status = "QUEUED".equals(res.getStatus()) ? HttpStatus.ACCEPTED : HttpStatus.CREATED;
            return ResponseEntity.status(status).body(res);
        } catch (SecurityException e) {
            return forbiddenResponse(e.getMessage());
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
     * Returns HTTP 202 when queued for background extraction, matching multipart semantics (A37).
     */
    @PostMapping(value = {"/documents", "/documents/json"}, consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ExternalDocumentIngestResponse> ingestJson(
            @RequestBody ExternalDocumentIngestRequest request,
            Authentication authentication) {
        ApiKeyPrincipal key = requireScope(authentication, "INGEST");
        if (key == null) {
            return forbiddenResponse("API key lacks INGEST scope");
        }
        try {
            ExternalDocumentIngestResponse res = ingestionService.ingest(null, request, key.toString(), key);
            HttpStatus status = "QUEUED".equals(res.getStatus()) ? HttpStatus.ACCEPTED : HttpStatus.CREATED;
            return ResponseEntity.status(status).body(res);
        } catch (SecurityException e) {
            return forbiddenResponse(e.getMessage());
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(
                    ExternalDocumentIngestResponse.builder().success(false).error(e.getMessage()).build());
        } catch (Exception e) {
            log.error("External JSON ingestion failed: {}", e.getMessage(), e);
            return ResponseEntity.internalServerError().body(
                    ExternalDocumentIngestResponse.builder().success(false).error("The document could not be stored. See the server log").build());
        }
    }

    /** Lists documents owned by this API key (or all documents for ADMIN-scoped keys), newest first. */
    @GetMapping("/documents")
    public ResponseEntity<?> listDocuments(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "100") int size,
            Authentication authentication) {
        ApiKeyPrincipal key = requireScope(authentication, "READ");
        if (key == null) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("success", false, "error", "API key lacks READ scope"));
        }
        return ResponseEntity.ok(ingestionService.listDocuments(page, size, key));
    }

    /** Retrieves details of a single ingested document owned by this API key (or any for ADMIN-scoped keys). */
    @GetMapping("/documents/{id}")
    public ResponseEntity<ExternalDocumentIngestResponse> getDocument(@PathVariable Long id,
                                                                      Authentication authentication) {
        ApiKeyPrincipal key = requireScope(authentication, "READ");
        if (key == null) {
            return forbiddenResponse("API key lacks READ scope");
        }
        try {
            return ResponseEntity.ok(ingestionService.getDocument(id, key));
        } catch (SecurityException e) {
            return forbiddenResponse(e.getMessage());
        } catch (NoSuchElementException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(
                    ExternalDocumentIngestResponse.builder().success(false).error(e.getMessage()).build());
        }
    }

    /**
     * Deletes a document by {@code documentId} after verifying DELETE scope and key provenance (A09).
     */
    @DeleteMapping("/documents/{id}")
    public ResponseEntity<Map<String, Object>> deleteDocument(@PathVariable Long id,
                                                              Authentication authentication) {
        ApiKeyPrincipal key = requireScope(authentication, "DELETE");
        if (key == null) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("success", false, "error", "API key lacks DELETE scope"));
        }
        try {
            int deletedChunks = ingestionService.deleteDocumentById(id, key);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("success", true);
            body.put("deletedDocumentId", id);
            body.put("deletedChunks", deletedChunks);
            return ResponseEntity.ok(body);
        } catch (SecurityException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of(
                    "success", false,
                    "error", e.getMessage()
            ));
        } catch (NoSuchElementException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of(
                    "success", false,
                    "error", e.getMessage()
            ));
        }
    }

    private static ApiKeyPrincipal requireScope(Authentication authentication, String scope) {
        if (authentication == null || !(authentication.getPrincipal() instanceof ApiKeyPrincipal key)) {
            return null;
        }
        return key.hasScope(scope) ? key : null;
    }

    private static ResponseEntity<ExternalDocumentIngestResponse> forbiddenResponse(String message) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .body(ExternalDocumentIngestResponse.builder().success(false).error(message).build());
    }
}
