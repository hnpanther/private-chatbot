package com.hnp.privatechatbot.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * JSON response returned by external document ingestion and lookup endpoints
 * ({@code /api/v1/external/documents}).
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ExternalDocumentIngestResponse {

    private boolean success;
    private Long documentId;
    private String filename;
    private boolean fileStored;
    private long fileSize;
    private String sha256;
    private String status;
    private boolean globalScope;
    private List<Long> assignedChatbotIds;
    private List<String> chatbotTags;
    private int chunkCount;
    private List<String> chunkIds;
    private String error;
}
