package com.hnp.privatechatbot.util;

import com.hnp.privatechatbot.entity.Department;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.Set;

/**
 * Stateless tree operations for hierarchical {@link Department} structures:
 * downward descendant expansion, cycle detection, and pre-order hierarchical sorting.
 */
public final class DepartmentHierarchyUtil {

    private DepartmentHierarchyUtil() {
    }

    /**
     * Expands a user's directly assigned departments downward to include all child, grandchild,
     * and deeper descendant sub-departments.
     *
     * @param assignedDepartments departments directly assigned to the user
     * @param allDepartments      complete list of departments loaded from the database
     * @param activeOnly          when true, skips inactive departments and does not traverse through inactive subtrees
     * @return effective department set containing the assigned departments plus all matching descendants
     */
    public static Set<Department> expandWithDescendants(Collection<Department> assignedDepartments,
                                                        Collection<Department> allDepartments,
                                                        boolean activeOnly) {
        if (assignedDepartments == null || assignedDepartments.isEmpty()) {
            return Collections.emptySet();
        }
        if (allDepartments == null || allDepartments.isEmpty()) {
            Set<Department> direct = new LinkedHashSet<>();
            for (Department d : assignedDepartments) {
                if (d != null && (!activeOnly || d.isActive())) {
                    direct.add(d);
                }
            }
            return direct;
        }

        Map<Long, Department> byId = new HashMap<>();
        Map<Long, List<Department>> childrenByParentId = new HashMap<>();
        for (Department d : allDepartments) {
            if (d == null || d.getId() == null) {
                continue;
            }
            byId.put(d.getId(), d);
            if (d.getParent() != null && d.getParent().getId() != null) {
                childrenByParentId
                        .computeIfAbsent(d.getParent().getId(), k -> new ArrayList<>())
                        .add(d);
            }
        }

        Set<Department> effective = new LinkedHashSet<>();
        Set<Long> visitedIds = new HashSet<>();
        Queue<Department> queue = new ArrayDeque<>();

        for (Department assigned : assignedDepartments) {
            if (assigned == null) {
                continue;
            }
            Department canonical = assigned.getId() != null && byId.containsKey(assigned.getId())
                    ? byId.get(assigned.getId())
                    : assigned;
            if (activeOnly && !canonical.isActive()) {
                continue;
            }
            if (canonical.getId() == null || visitedIds.add(canonical.getId())) {
                effective.add(canonical);
                queue.add(canonical);
            }
        }

        while (!queue.isEmpty()) {
            Department current = queue.poll();
            if (current.getId() == null) {
                continue;
            }
            List<Department> children = childrenByParentId.getOrDefault(current.getId(), Collections.emptyList());
            for (Department child : children) {
                if (activeOnly && !child.isActive()) {
                    continue;
                }
                if (visitedIds.add(child.getId())) {
                    effective.add(child);
                    queue.add(child);
                }
            }
        }

        return effective;
    }

    /**
     * Checks whether assigning {@code candidateParent} as the parent of {@code departmentId}
     * would introduce a self-reference or ancestor loop.
     */
    public static boolean createsCycle(Long departmentId, Department candidateParent) {
        if (departmentId == null || candidateParent == null) {
            return false;
        }
        Set<Long> visited = new HashSet<>();
        Department cursor = candidateParent;
        int guard = 0;
        while (cursor != null && guard++ < 50) {
            if (Objects.equals(departmentId, cursor.getId())) {
                return true;
            }
            if (cursor.getId() != null && !visited.add(cursor.getId())) {
                return true;
            }
            cursor = cursor.getParent();
        }
        return false;
    }

    /**
     * Sorts departments in pre-order tree traversal so child sub-departments appear immediately
     * beneath their parent department in tables and dropdown selectors.
     */
    public static List<Department> sortHierarchically(Collection<Department> departments) {
        if (departments == null || departments.isEmpty()) {
            return Collections.emptyList();
        }
        List<Department> list = new ArrayList<>(departments);
        Comparator<Department> byName = Comparator.comparing(
                d -> d.getName() != null ? d.getName() : "",
                String.CASE_INSENSITIVE_ORDER
        );

        Set<Long> presentIds = new HashSet<>();
        Map<Long, List<Department>> childrenMap = new HashMap<>();
        for (Department d : list) {
            if (d.getId() != null) {
                presentIds.add(d.getId());
            }
        }

        List<Department> roots = new ArrayList<>();
        for (Department d : list) {
            Long parentId = d.getParent() != null ? d.getParent().getId() : null;
            if (parentId == null || !presentIds.contains(parentId)) {
                roots.add(d);
            } else {
                childrenMap.computeIfAbsent(parentId, k -> new ArrayList<>()).add(d);
            }
        }

        roots.sort(byName);
        childrenMap.values().forEach(children -> children.sort(byName));

        List<Department> ordered = new ArrayList<>(list.size());
        Set<Long> emitted = new HashSet<>();
        for (Department root : roots) {
            appendSubtree(root, childrenMap, ordered, emitted);
        }
        // Fallback for any disconnected/cyclic nodes
        for (Department d : list) {
            if (d.getId() == null || !emitted.contains(d.getId())) {
                ordered.add(d);
            }
        }
        return ordered;
    }

    private static void appendSubtree(Department node,
                                      Map<Long, List<Department>> childrenMap,
                                      List<Department> ordered,
                                      Set<Long> emitted) {
        if (node.getId() != null && !emitted.add(node.getId())) {
            return;
        }
        ordered.add(node);
        if (node.getId() != null) {
            for (Department child : childrenMap.getOrDefault(node.getId(), Collections.emptyList())) {
                appendSubtree(child, childrenMap, ordered, emitted);
            }
        }
    }
}
