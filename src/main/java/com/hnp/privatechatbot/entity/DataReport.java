package com.hnp.privatechatbot.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.Set;

/**
 * A read-only query on the external report database, written and approved by a full administrator.
 *
 * <p>A chat may use it only when the report is enabled, the chatbot is in {@link #chatBots} and the user belongs
 * to one of {@link #departments}. An empty set therefore means that nobody can use the report.
 */
@Entity
@Table(name = "data_reports")
@Getter
@Setter
@NoArgsConstructor
public class DataReport {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, unique = true, length = 150)
    private String title;

    /** Tells the model what the report answers, usually with sample questions. */
    @Column(nullable = false, length = 2000)
    private String description;

    @Column(name = "sql_text", nullable = false, columnDefinition = "TEXT")
    private String sqlText;

    /** JSON list of {@code ReportParameter}. */
    @Column(nullable = false, columnDefinition = "TEXT")
    private String parameters = "[]";

    /** Own row limit, or null for the configured one. */
    @Column(name = "max_rows")
    private Integer maxRows;

    /** Result columns that the application adds up, one name per line. Null when there are none. */
    @Column(name = "total_columns", columnDefinition = "TEXT")
    private String totalColumns;

    @Column(nullable = false)
    private boolean enabled;

    @Column(name = "updated_by")
    private String updatedBy;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt = LocalDateTime.now();

    @ManyToMany(fetch = FetchType.LAZY)
    @JoinTable(name = "data_report_chatbots",
            joinColumns = @JoinColumn(name = "report_id"),
            inverseJoinColumns = @JoinColumn(name = "chatbot_id"))
    private Set<ChatBot> chatBots = new HashSet<>();

    @ManyToMany(fetch = FetchType.LAZY)
    @JoinTable(name = "data_report_departments",
            joinColumns = @JoinColumn(name = "report_id"),
            inverseJoinColumns = @JoinColumn(name = "department_id"))
    private Set<Department> departments = new HashSet<>();

    /** {@link #totalColumns} as a list. */
    public java.util.List<String> totals() {
        return totalColumns == null ? java.util.List.of()
                : totalColumns.lines().map(String::strip).filter(line -> !line.isEmpty()).toList();
    }
}
