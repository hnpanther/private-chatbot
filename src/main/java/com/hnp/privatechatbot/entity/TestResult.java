package com.hnp.privatechatbot.entity;

import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * Immutable per-question result recorded during a {@link TestRun} (Phase 16).
 */
@Entity
@Table(name = "test_results")
@Data
@NoArgsConstructor
public class TestResult {

    public enum Status {
        PASS("موفق"),
        FAIL("ناموفق"),
        REVIEW("نیازمند بازبینی دستی"),
        UNMEASURED("اندازه‌گیری نشد");

        private final String labelFa;

        Status(String labelFa) {
            this.labelFa = labelFa;
        }

        public String getLabelFa() {
            return labelFa;
        }
    }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "run_id", nullable = false)
    private Long runId;

    @Column(name = "question_id")
    private Long questionId;

    @Column(name = "question_snapshot", nullable = false, columnDefinition = "TEXT")
    private String questionSnapshot;

    @Column(name = "expected_snapshot_json", columnDefinition = "TEXT")
    private String expectedSnapshotJson;

    @Column(name = "actual_sources_json", columnDefinition = "TEXT")
    private String actualSourcesJson;

    @Column(name = "actual_answer", columnDefinition = "TEXT")
    private String actualAnswer;

    @Column(name = "source_found")
    private Boolean sourceFound;

    @Column(name = "first_source_rank")
    private Integer firstSourceRank;

    @Column(name = "answer_correct")
    private Boolean answerCorrect;

    @Column(name = "no_answer_correct")
    private Boolean noAnswerCorrect;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private Status status = Status.REVIEW;

    /** Optional reviewer overrule ({@code PASS} or {@code FAIL}). */
    @Column(name = "manual_override", length = 20)
    private String manualOverride;

    @Column(name = "manual_note", length = 500)
    private String manualNote;

    @Column(name = "latency_ms", nullable = false)
    private long latencyMs = 0L;

    @Column(name = "tokens_used", nullable = false)
    private long tokensUsed = 0L;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt = LocalDateTime.now();

    /** Effective pass/fail/review status after applying any reviewer manual overrule. */
    @Transient
    public Status getEffectiveStatus() {
        if ("PASS".equalsIgnoreCase(manualOverride)) return Status.PASS;
        if ("FAIL".equalsIgnoreCase(manualOverride)) return Status.FAIL;
        return status;
    }
}
