package com.hnp.privatechatbot.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * One user's rating of one assistant reply, with the administrator's review.
 *
 * <p>The question, answer and sources are copies. Regenerating a reply deletes the message, and the rejected
 * version is the one a reviewer needs. The database deletes this row together with its conversation.
 */
@Entity
@Table(name = "message_feedback")
@Getter
@Setter
@NoArgsConstructor
public class MessageFeedback {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Rated message. The database sets it to null when that reply is regenerated. */
    @Column(name = "message_id")
    private Long messageId;

    @lombok.ToString.Exclude
    @lombok.EqualsAndHashCode.Exclude
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "session_id", nullable = false)
    private ChatSession session;

    @Column(nullable = false)
    private boolean helpful;

    /** Set only for a reply that was not helpful. */
    @Enumerated(EnumType.STRING)
    @Column(length = 32)
    private FeedbackReason reason;

    @Column(name = "user_comment", length = 1000)
    private String comment;

    @Column(nullable = false, columnDefinition = "TEXT")
    private String question;

    @Column(nullable = false, columnDefinition = "TEXT")
    private String answer;

    /** Serialized citations, in the same format as {@link ChatMessage#getRagSources()}. */
    @Column(name = "rag_sources", columnDefinition = "TEXT")
    private String ragSources;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt = LocalDateTime.now();

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt = LocalDateTime.now();

    @Column(nullable = false)
    private boolean reviewed;

    @Column(name = "review_note", length = 1000)
    private String reviewNote;

    @Column(name = "reviewed_by")
    private String reviewedBy;

    @Column(name = "reviewed_at")
    private LocalDateTime reviewedAt;
}
