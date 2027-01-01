package com.hnp.privatechatbot.entity;

import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * Content-free audit event recorded whenever a {@link GuardrailRule} matches a question or answer (Phase 15).
 * Never stores the sensitive matched text or full user prompt/reply.
 */
@Entity
@Table(name = "guardrail_events")
@Data
@NoArgsConstructor
public class GuardrailEvent {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "rule_id")
    private Long ruleId;

    @Column(name = "rule_name", nullable = false, length = 150)
    private String ruleName;

    @Column(nullable = false, length = 20)
    private String action;

    @Column(nullable = false, length = 16)
    private String mode;

    /** Direction checked: {@code QUESTION} or {@code ANSWER}. */
    @Column(nullable = false, length = 16)
    private String direction;

    @Column(name = "chatbot_id")
    private Long chatbotId;

    @Column(name = "user_id")
    private Long userId;

    /** Detector or rule type label (never the raw matched PII value). */
    @Column(name = "matched_detector", length = 80)
    private String matchedDetector;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt = LocalDateTime.now();
}
