package com.hnp.privatechatbot.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * One version of a workbook and/or PDF built from a single {@link AnalysisSnapshot}.
 * Each format has its own state. A later version points at the previous one and does not replace it.
 */
@Entity
@Table(name = "analysis_reports")
@Data
@NoArgsConstructor
public class AnalysisReport {

    public static final String NONE = "NONE";
    public static final String READY = "READY";
    public static final String FAILED = "FAILED";

    @Id
    @Column(length = 36)
    private String id;

    @lombok.ToString.Exclude
    @lombok.EqualsAndHashCode.Exclude
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "owner_id", nullable = false)
    private User owner;

    @lombok.ToString.Exclude
    @lombok.EqualsAndHashCode.Exclude
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "snapshot_id", nullable = false)
    private AnalysisSnapshot snapshot;

    @lombok.ToString.Exclude
    @lombok.EqualsAndHashCode.Exclude
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "session_id")
    private ChatSession session;

    @Column(nullable = false)
    private int version;

    /** Earlier version of the same snapshot. Absent on the first version. */
    @lombok.ToString.Exclude
    @lombok.EqualsAndHashCode.Exclude
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "prior_id")
    private AnalysisReport prior;

    @Column(nullable = false, length = 8)
    private String language;

    @Column(name = "xlsx_state", nullable = false, length = 16)
    private String xlsxState;

    @Column(name = "pdf_state", nullable = false, length = 16)
    private String pdfState;

    @Column(name = "xlsx_failure", length = 80)
    private String xlsxFailure;

    @Column(name = "pdf_failure", length = 80)
    private String pdfFailure;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt = LocalDateTime.now();
}
