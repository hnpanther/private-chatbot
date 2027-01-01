package com.hnp.privatechatbot.entity;

import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * Reusable slash-command prompt template managed by administrators and invoked via {@code /<slashKey>}
 * in the chat composer (Phase 12).
 */
@Entity
@Table(name = "prompt_templates")
@Data
@NoArgsConstructor
public class PromptTemplate {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Unique slash trigger without leading slash (e.g., {@code summary} or {@code خلاصه}). */
    @Column(name = "slash_key", nullable = false, unique = true, length = 60)
    private String slashKey;

    @Column(nullable = false, length = 150)
    private String title;

    @Column(length = 300)
    private String description;

    /** Prompt text inserted into the user's composer when selected. */
    @Column(nullable = false, columnDefinition = "TEXT")
    private String body;

    /** Optional chatbot scope (null = available across chatbots). */
    @Column(name = "chatbot_id")
    private Long chatbotId;

    /** Optional department scope (null = available across departments). */
    @Column(name = "department_id")
    private Long departmentId;

    @Column(nullable = false)
    private boolean enabled = true;

    @Column(name = "created_by", length = 150)
    private String createdBy;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt = LocalDateTime.now();

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt = LocalDateTime.now();

    @PreUpdate
    void preUpdate() {
        this.updatedAt = LocalDateTime.now();
    }
}
