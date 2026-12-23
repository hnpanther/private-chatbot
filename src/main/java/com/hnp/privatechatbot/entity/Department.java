package com.hnp.privatechatbot.entity;

import jakarta.persistence.*;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;
import lombok.ToString;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Set;

/**
 * Organizational department supporting multi-level parent/child hierarchy.
 *
 * <p>Access inheritance semantics:
 * <ul>
 *   <li>A user (or {@code ROLE_DEPT_ADMIN}) assigned to a parent department (e.g. {@code IT})
 *       automatically inherits access to chatbots and scoped resources of all descendant
 *       sub-departments (e.g. {@code Helpdesk}, {@code Network}, {@code Security}).</li>
 *   <li>A user assigned only to a child sub-department ({@code Helpdesk}) accesses only
 *       {@code Helpdesk} (and any children beneath it), never parent-only or sibling departments.</li>
 * </ul>
 */
@Entity
@Table(name = "departments")
@Data
@NoArgsConstructor
public class Department {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Persian display name. */
    @Column(nullable = false, length = 100)
    private String name;

    /** Optional English name / code (used for API or reporting). */
    @Column(name = "name_en", length = 100)
    private String nameEn;

    @Column(length = 500)
    private String description;

    /** Code of this department in the external report database. Rows of a department without a code stay hidden. */
    @Column(name = "report_code", length = 50)
    private String reportCode;

    @Column(nullable = false)
    private boolean active = true;

    /** Optional parent department (null for top-level root departments). */
    @ManyToOne(fetch = FetchType.EAGER)
    @JoinColumn(name = "parent_id")
    @ToString.Exclude
    @EqualsAndHashCode.Exclude
    private Department parent;

    @OneToMany(mappedBy = "department", cascade = CascadeType.ALL)
    @ToString.Exclude
    @EqualsAndHashCode.Exclude
    private List<ChatBot> chatBots = new ArrayList<>();

    /**
     * Returns the full breadcrumb display path from the root ancestor down to this department
     * (e.g. {@code "فناوری اطلاعات › Helpdesk"}), protected against accidental cycles.
     */
    @Transient
    public String getFullHierarchyName() {
        if (parent == null) {
            return name != null ? name : "";
        }
        LinkedList<String> segments = new LinkedList<>();
        Set<Long> visited = new HashSet<>();
        Department cursor = this;
        int guard = 0;
        while (cursor != null && guard++ < 20) {
            if (cursor.getId() != null && !visited.add(cursor.getId())) {
                break;
            }
            if (cursor.getName() != null) {
                segments.addFirst(cursor.getName());
            }
            cursor = cursor.getParent();
        }
        return String.join(" › ", segments);
    }

    /** Returns 0 for root departments, 1 for direct children, 2 for grandchildren, etc. */
    @Transient
    public int getHierarchyDepth() {
        int depth = 0;
        Set<Long> visited = new HashSet<>();
        Department cursor = this.parent;
        while (cursor != null && depth < 20) {
            if (cursor.getId() != null && !visited.add(cursor.getId())) {
                break;
            }
            depth++;
            cursor = cursor.getParent();
        }
        return depth;
    }
}
