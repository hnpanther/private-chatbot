package com.hnp.privatechatbot.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.util.List;

/**
 * Payload sent by the frontend JS to POST /api/chat/send.
 * If {@code sessionId} is null the backend creates a new session automatically.
 */
@Data
public class ChatRequest {

    @NotNull
    private Long chatbotId;

    /** Null on the first turn of a new conversation. */
    private Long sessionId;

    @NotBlank
    @Size(max = 100_000, message = "متن پیام بیش از اندازه بلند است")
    private String message;

    /**
     * Optional per-turn override for reasoning/thinking mode.
     * When null, the chatbot's default {@code thinkingEnabled} setting is used.
     */
    private Boolean thinkingEnabled;

    /** Private file ids claimed by this turn. Empty for an ordinary text message. */
    @Size(max = 50)
    private List<String> attachmentIds;

    /**
     * {@code AUTO}, {@code ATTACHMENTS_ONLY} or {@code COMBINED}.
     * Blank keeps the automatic mode.
     */
    private String retrievalMode;

    /**
     * When true (Phase 12 Temporary Chat), runs full authorized RAG/LLM/Guardrails without
     * persisting any session or message rows in PostgreSQL.
     */
    private Boolean temporary;

    /** In-memory prior turns sent only during temporary chats (never stored in the database). */
    @Valid
    @Size(max = 20)
    private List<TemporaryTurn> temporaryHistory;

    /** Single prior message supplied by the browser during a temporary chat session. */
    @Data
    public static class TemporaryTurn {
        private String role;
        @Size(max = 20_000)
        private String content;
    }
}
