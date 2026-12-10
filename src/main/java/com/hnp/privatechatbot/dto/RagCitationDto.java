package com.hnp.privatechatbot.dto;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Collections;
import java.util.List;

/**
 * Grounded knowledge base citation attached to an assistant reply when RAG chunks were retrieved.
 *
 * @param source     human-readable source document filename (e.g., {@code "hr-policy.pdf"})
 * @param location   unit/page/chunk label (e.g., {@code "Page 4"} or {@code "Chunk 2"})
 * @param snippet    short excerpt from the matched chunk shown in the expandable citation preview
 * @param documentId database ID of the {@code KnowledgeDocument} if uploaded in-app, or null for external chunks
 */
public record RagCitationDto(
        String source,
        String location,
        String snippet,
        Long documentId
) {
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
