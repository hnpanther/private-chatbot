package com.hnp.privatechatbot.entity;

import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * One background quality-evaluation execution against a chatbot's {@link TestQuestion} set (Phase 16).
 */
@Entity
@Table(name = "test_runs")
@Data
@NoArgsConstructor
public class TestRun {

    public enum Mode {
        SOURCES_ONLY("فقط بررسی منابع (بدون مدل چت)"),
        SOURCES_AND_ANSWERS("بررسی منابع و کیفیت پاسخ مدل");

        private final String labelFa;

        Mode(String labelFa) {
            this.labelFa = labelFa;
        }

        public String getLabelFa() {
            return labelFa;
        }
    }

    public enum Status {
        QUEUED("در صف"),
        RUNNING("در حال اجرا"),
        COMPLETED("تکمیل‌شده"),
        CANCELLED("لغوشده"),
        FAILED("خطا");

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

    @Column(name = "chatbot_id", nullable = false)
    private Long chatbotId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 30)
    private Mode mode = Mode.SOURCES_ONLY;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private Status status = Status.QUEUED;

    @Column(name = "started_by", length = 150)
    private String startedBy;

    @Column(name = "total_questions", nullable = false)
    private int totalQuestions = 0;

    @Column(name = "completed_questions", nullable = false)
    private int completedQuestions = 0;

    @Column(name = "sources_found_count", nullable = false)
    private int sourcesFoundCount = 0;

    @Column(name = "answers_correct_count", nullable = false)
    private int answersCorrectCount = 0;

    @Column(name = "unmeasured_count", nullable = false)
    private int unmeasuredCount = 0;

    @Column(name = "estimated_tokens", nullable = false)
    private long estimatedTokens = 0L;

    /** Redacted JSON snapshot of model/RAG/prompt-hash configuration at run time (never contains secrets). */
    @Column(name = "config_snapshot_json", columnDefinition = "TEXT")
    private String configSnapshotJson;

    @Column(name = "error_message", length = 500)
    private String errorMessage;

    @Column(name = "started_at", nullable = false)
    private LocalDateTime startedAt = LocalDateTime.now();

    @Column(name = "finished_at")
    private LocalDateTime finishedAt;
}
