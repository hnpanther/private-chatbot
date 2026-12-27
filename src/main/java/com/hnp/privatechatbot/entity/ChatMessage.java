package com.hnp.privatechatbot.entity;

import com.hnp.privatechatbot.util.AnswerText;
import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * Single turn in a {@link ChatSession}: either a user message, an AI reply, or a system prompt.
 * Token counts are stored for future analytics but are not yet populated by the LLM call.
 */
@Entity
@Table(name = "chat_messages")
@Data
@NoArgsConstructor
public class ChatMessage {

    /** Identifies who produced the message in the conversation. */
    public enum Role {
        USER,
        ASSISTANT,
        SYSTEM
    }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private Role role;

    @Column(nullable = false, columnDefinition = "TEXT")
    private String content;

    /** Hide legacy reasoning from chat history, clipboard, exports and the audit view. */
    @Transient
    public String getDisplayContent() {
        if (role != Role.ASSISTANT) return content;
        String answer = AnswerText.clean(content);
        return answer.isBlank() ? "پاسخ نهایی از مدل دریافت نشد." : answer;
    }

    /** Validated ordered blocks for assistant replies. Null keeps legacy Markdown unchanged. */
    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.JSON)
    @Column(name = "rich_blocks")
    private String richBlocks;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt = LocalDateTime.now();

    /** Number of prompt tokens consumed (estimated or provider-reported for analytics). */
    @Column(name = "input_tokens")
    private Integer inputTokens;

    /** Number of completion tokens produced (estimated or provider-reported for analytics). */
    @Column(name = "output_tokens")
    private Integer outputTokens;

    /**
     * Serialized JSON array of {@code RagCitationDto} records listing the knowledge base chunks
     * retrieved to ground an assistant response. Null when no RAG sources were used.
     */
    @Column(name = "rag_sources", columnDefinition = "TEXT")
    private String ragSources;

    @lombok.ToString.Exclude
    @lombok.EqualsAndHashCode.Exclude
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "session_id", nullable = false)
    private ChatSession session;
}
