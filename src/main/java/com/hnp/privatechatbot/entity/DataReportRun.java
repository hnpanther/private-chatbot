package com.hnp.privatechatbot.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/** Audit entry of one report run. Names are copies, and returned rows are never stored. */
@Entity
@Table(name = "data_report_runs")
@Getter
@Setter
@NoArgsConstructor
public class DataReportRun {

    /** How the run ended. */
    public enum Outcome {
        OK("موفق"), EMPTY("بدون نتیجه"), TIMEOUT("طولانی شد"), UNREACHABLE("دیتابیس در دسترس نبود"), FAILED("خطای کوئری");

        private final String titleFa;

        Outcome(String titleFa) {
            this.titleFa = titleFa;
        }

        public String getTitleFa() {
            return titleFa;
        }
    }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Null for a trial of an unsaved report. The database also clears it when the report is deleted. */
    @Column(name = "report_id")
    private Long reportId;

    @Column(name = "report_title", nullable = false, length = 150)
    private String reportTitle;

    @Column(nullable = false)
    private String username;

    /** Null for a trial run in the admin panel. */
    @Column(name = "chatbot_name", length = 150)
    private String chatbotName;

    /** Filter values as they were shown to the user. */
    @Column(columnDefinition = "TEXT")
    private String filters;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private Outcome outcome;

    @Column(name = "row_count", nullable = false)
    private int rowCount;

    @Column(name = "duration_ms", nullable = false)
    private long durationMs;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt = LocalDateTime.now();
}
