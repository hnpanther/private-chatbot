package com.hnp.privatechatbot.dto;

import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;
import java.util.Map;

/**
 * Request payload for the external document &amp; pre-computed embedding ingestion API
 * ({@code POST /api/v1/external/documents}).
 *
 * <p>Can be submitted either:
 * <ul>
 *   <li>As the {@code payload} JSON part of a {@code multipart/form-data} request alongside a binary {@code file} part</li>
 *   <li>Directly as an {@code application/json} body (with optional {@code fileBase64} if raw file persistence is also desired)</li>
 * </ul>
 */
@Data
@NoArgsConstructor
public class ExternalDocumentIngestRequest {

    /** Original filename shown in the Knowledge Base UI and grounded chat citations (e.g., {@code "contract-1405.pdf"}). */
    private String filename;

    /** Optional MIME type (e.g., {@code "application/pdf"}). */
    private String contentType;

    /** Optional Base64-encoded raw file bytes when calling the pure JSON endpoint without multipart. */
    private String fileBase64;

    /**
     * When true, chunks are searchable by every RAG-enabled chatbot.
     * When false (or null when chatbotIds/chatbotTags are specified), visibility is scoped to the specified chatbots/tags.
     */
    private Boolean globalScope;

    /** Numeric IDs of chatbots in this system allowed to search this document's chunks. */
    private List<Long> chatbotIds;

    /**
     * Optional RAG filter tags (stored in {@code metadata.chatbot_id}, e.g., {@code ["hr", "finance"]}),
     * matching chatbots configured with overlapping {@code ragFilterKey} values.
     */
    private List<String> chatbotTags;

    /**
     * Pre-chunked (and optionally pre-embedded) text segments extracted by the external pipeline.
     * When omitted alongside an uploaded {@code file}, the file is queued for local Apache Tika extraction.
     */
    private List<ChunkPayload> chunks;

    @Data
    @NoArgsConstructor
    public static class ChunkPayload {
        /** Extracted/OCR'd chunk text (required). */
        private String content;

        /**
         * Pre-computed float vector matching {@code PGVECTOR_DIMENSIONS} (e.g. 1024 floats).
         * When provided, inserted directly into {@code vector_store} without invoking an embedding model.
         * When null/empty, the server computes the embedding via its configured {@code VectorStore}.
         */
        private List<Double> embedding;

        /** Optional 1-based page, slide, or worksheet number for grounded chat citations. */
        private Integer page;

        /** Optional human-readable location label (e.g. {@code "صفحه ۴"} or {@code "ماده ۲"}). */
        private String unitLabel;

        /** Optional custom metadata merged into {@code vector_store.metadata} JSONB. */
        private Map<String, Object> metadata;
    }
}
