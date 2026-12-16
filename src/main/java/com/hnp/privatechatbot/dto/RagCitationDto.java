package com.hnp.privatechatbot.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.EnumSet;

/**
 * Grounded knowledge base citation attached to an assistant reply when RAG chunks were retrieved.
 *
 * @param source     human-readable source document filename (e.g., {@code "hr-policy.pdf"})
 * @param location   unit/page/chunk label (e.g., {@code "Page 4"} or {@code "Chunk 2"})
 * @param snippet    short excerpt from the matched chunk shown in the expandable citation preview
 * @param semanticScore highest cosine similarity among selected chunks at this location
 * @param methods    retrieval paths for this citation, omitted for legacy replies and non-admins
 * @param documentId database ID of the {@code KnowledgeDocument} if uploaded in-app, or null for external chunks
 * @param attachmentId private file id when the passage came from a chat attachment, otherwise null
 */
public record RagCitationDto(
        String source,
        String location,
        String snippet,
        Long documentId,
        @JsonInclude(JsonInclude.Include.NON_EMPTY) Set<Method> methods,
        @JsonInclude(JsonInclude.Include.NON_NULL) Double semanticScore,
        @JsonInclude(JsonInclude.Include.NON_NULL) Diagnostics diagnostics,
        @JsonInclude(JsonInclude.Include.NON_NULL) String attachmentId
) {
    /** Retrieval provenance describes evidence supplied to the model, not claims it generated. */
    public enum Method { SEMANTIC, KEYWORD, EXACT, METADATA }

    /** Stored once per catalog response. Standard citation projections discard this field. */
    public record Diagnostics(String intent, String documentType, String identifiers, int accessibleFiles,
                              int matchedGroups, int matchedFiles, int candidateChunks, int selectedChunks,
                              boolean modelUsed) {}

    /** Existing semantic callers do not require a query trace. */
    public RagCitationDto(String source, String location, String snippet, Long documentId,
                          Set<Method> methods, Double semanticScore) {
        this(source, location, snippet, documentId, methods, semanticScore, null, null);
    }

    /** A passage from one private file. The id is how later views hide a deleted file. */
    public static RagCitationDto attachment(String source, String location, String snippet, String attachmentId,
                                            Set<Method> methods, Double semanticScore) {
        return new RagCitationDto(source, location, snippet, null, methods, semanticScore, null, attachmentId);
    }

    /** Attach a single administrator-facing trace to the first citation. */
    public RagCitationDto withDiagnostics(Diagnostics trace) {
        return new RagCitationDto(source, location, snippet, documentId, methods, semanticScore, trace, attachmentId);
    }

    /** Legacy JSON has no provenance. Never infer a method for those replies. */
    public RagCitationDto {
        methods = methods == null || methods.isEmpty() ? Set.of() : Collections.unmodifiableSet(EnumSet.copyOf(methods));
        if (!methods.contains(Method.SEMANTIC) || semanticScore == null || !Double.isFinite(semanticScore)
                || semanticScore < -1 || semanticScore > 1) semanticScore = null;
    }

    /** Retain compatibility with stored citations that predate semantic scores. */
    public RagCitationDto(String source, String location, String snippet, Long documentId, Set<Method> methods) {
        this(source, location, snippet, documentId, methods, null);
    }

    /** A citation safe for ordinary citation viewers. */
    public RagCitationDto(String source, String location, String snippet, Long documentId) {
        this(source, location, snippet, documentId, Set.of());
    }

    /** Keep every contributing method when multiple chunks share a location. */
    public RagCitationDto mergeMethods(RagCitationDto other) {
        var combined = EnumSet.noneOf(Method.class);
        combined.addAll(methods);
        combined.addAll(other.methods);
        boolean higher = other.semanticScore != null && (semanticScore == null || other.semanticScore > semanticScore);
        return new RagCitationDto(source, location, higher ? other.snippet : snippet, documentId,
                combined, higher ? other.semanticScore : semanticScore, diagnostics, attachmentId);
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<List<RagCitationDto>> LIST_TYPE = new TypeReference<>() {};

    /** Serializes a citation list to compact JSON for storage in {@code ChatMessage.ragSources}. */
    public static String toJson(List<RagCitationDto> citations) {
        if (citations == null || citations.isEmpty()) {
            return null;
        }
        try {
            return MAPPER.writeValueAsString(citations);
        } catch (Exception e) {
            return null;
        }
    }

    /** Deserializes stored JSON back into a list of citations, returning an empty list on blank or malformed input. */
    public static List<RagCitationDto> fromJson(String json) {
        if (json == null || json.isBlank()) {
            return Collections.emptyList();
        }
        try {
            return MAPPER.readValue(json, LIST_TYPE);
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }
}
