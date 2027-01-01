package com.hnp.privatechatbot.entity;

import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * Per-chatbot answer-quality evaluation question (Phase 16).
 * Strictly isolated from RAG retrieval, chat history, feedback, and user token quotas.
 */
@Entity
@Table(name = "test_questions")
@Data
@NoArgsConstructor
public class TestQuestion {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "chatbot_id", nullable = false)
    private Long chatbotId;

    @Column(nullable = false, columnDefinition = "TEXT")
    private String question;

    @Column(name = "normalized_question", nullable = false, columnDefinition = "TEXT")
    private String normalizedQuestion;

    /** JSON array of expected source document/report names (e.g. ["leave-policy.pdf"]). */
    @Column(name = "expected_sources_json", columnDefinition = "TEXT")
    private String expectedSourcesJson;

    /** JSON array of required facts/numbers/phrases expected in a correct answer. */
    @Column(name = "required_facts_json", columnDefinition = "TEXT")
    private String requiredFactsJson;

    /** When true, the assistant must report that no supporting evidence was found (tests hallucination resistance). */
    @Column(name = "expect_no_answer", nullable = false)
    private boolean expectNoAnswer = false;

    /** Optional JSON array of earlier conversation messages for follow-up test cases. */
    @Column(name = "earlier_messages_json", columnDefinition = "TEXT")
    private String earlierMessagesJson;

    @Column(length = 60)
    private String category;

    @Column(length = 500)
    private String note;

    @Column(nullable = false)
    private boolean enabled = true;

    @Column(name = "needs_review", nullable = false)
    private boolean needsReview = false;

    @Column(name = "created_by", length = 150)
    private String createdBy;

    @Column(name = "updated_by", length = 150)
    private String updatedBy;

    @Column(name = "reviewed_at")
    private LocalDateTime reviewedAt;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt = LocalDateTime.now();

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt = LocalDateTime.now();

    @PreUpdate
    void preUpdate() {
        this.updatedAt = LocalDateTime.now();
    }
}
