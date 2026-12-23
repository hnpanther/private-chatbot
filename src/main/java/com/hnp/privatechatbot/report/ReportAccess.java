package com.hnp.privatechatbot.report;

import com.hnp.privatechatbot.entity.DataReport;
import com.hnp.privatechatbot.entity.Department;
import com.hnp.privatechatbot.entity.Permission;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.repository.DepartmentRepository;
import com.hnp.privatechatbot.util.DepartmentHierarchyUtil;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.sql.Types;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Decides who may use a report and which rows it may return.
 *
 * <p>Both answers follow the chat rule: a user covers the own departments and everything below them, and an
 * administrator covers all departments. The row filter is a list of department codes bound by the server.
 */
@Component
@RequiredArgsConstructor
public class ReportAccess {

    private final DepartmentRepository departments;

    /** Departments whose reports and rows this user may see. */
    public Collection<Department> scope(User user) {
        List<Department> all = departments.findAll();
        if (user.hasRole("ROLE_ADMIN") || user.hasPermission(Permission.ADMIN_ALL_DEPARTMENTS)) {
            return all;
        }
        return DepartmentHierarchyUtil.expandWithDescendants(user.getDepartments(), all, true);
    }

    /** A report without departments is a draft and is available to nobody. */
    public boolean mayUse(DataReport report, Collection<Department> scope) {
        Set<Long> ids = scope.stream().map(Department::getId).collect(Collectors.toSet());
        return report.getDepartments().stream().anyMatch(d -> ids.contains(d.getId()));
    }

    /** Values of the placeholders that the model must not know. The code list is empty when no code is defined. */
    public Map<String, ReportDatabase.Binding> serverValues(User user, Collection<Department> scope) {
        List<String> codes = scope.stream().map(Department::getReportCode).filter(Objects::nonNull)
                .map(String::strip).filter(code -> !code.isEmpty()).distinct().sorted().toList();
        return Map.of(ReportSql.ALLOWED_DEPARTMENTS, new ReportDatabase.Binding(codes, Types.VARCHAR),
                ReportSql.CURRENT_USERNAME, new ReportDatabase.Binding(user.getUsername(), Types.VARCHAR));
    }
}
