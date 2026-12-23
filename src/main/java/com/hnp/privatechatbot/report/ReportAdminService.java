package com.hnp.privatechatbot.report;

import com.hnp.privatechatbot.dto.PageView;
import com.hnp.privatechatbot.entity.DataReport;
import com.hnp.privatechatbot.entity.DataReportRun;
import com.hnp.privatechatbot.entity.Department;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.repository.ChatBotRepository;
import com.hnp.privatechatbot.repository.DataReportRepository;
import com.hnp.privatechatbot.repository.DataReportRunRepository;
import com.hnp.privatechatbot.repository.DepartmentRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Definition, trial run and audit list of reports. Only a full administrator reaches these methods. */
@Service
@RequiredArgsConstructor
@Slf4j
public class ReportAdminService {

    /** Rows returned to the trial panel. */
    private static final int TRIAL_ROWS = 20;
    private static final int MAX_PARAMETERS = 20;
    private static final int MAX_TOTALS = 10;
    private static final Pattern NAME = Pattern.compile("[a-z_][a-z0-9_]{0,39}");

    private final ReportDatabase database;
    private final DataReportRepository reports;
    private final DataReportRunRepository runs;
    private final ChatBotRepository chatBots;
    private final DepartmentRepository departments;
    private final ReportAccess access;
    private final ReportRunner runner;

    /** Values of the edit form. */
    public record Draft(Long id, String title, String description, String sqlText, String parameters, Integer maxRows,
                        String totalColumns, boolean enabled, Set<Long> chatbotIds, Set<Long> departmentIds) {

        /** Empty form of a new report. */
        public static Draft blank() {
            return new Draft(null, "", "", "", "[]", null, "", true, Set.of(), Set.of());
        }

        static Draft of(DataReport r) {
            Set<Long> bots = new HashSet<>();
            r.getChatBots().forEach(b -> bots.add(b.getId()));
            Set<Long> units = new HashSet<>();
            r.getDepartments().forEach(d -> units.add(d.getId()));
            return new Draft(r.getId(), r.getTitle(), r.getDescription(), r.getSqlText(), r.getParameters(),
                    r.getMaxRows(), r.getTotalColumns(), r.isEnabled(), bots, units);
        }
    }

    /** One list row. {@code rowFilter} tells whether the query limits its rows to the user's departments. */
    public record Row(DataReport report, boolean rowFilter, String problem) {}

    @Transactional(readOnly = true)
    public List<Row> list() {
        return reports.findAllForAdmin().stream().map(report -> {
            try {
                Set<String> names = ReportSql.parse(report.getSqlText(), database.type()).parameters();
                String problem = report.getChatBots().isEmpty() ? "بدون چت‌بات، در دسترس هیچ‌کس نیست"
                        : report.getDepartments().isEmpty() ? "بدون واحد مجاز، در دسترس هیچ‌کس نیست" : null;
                return new Row(report, names.stream().anyMatch(ReportSql.SERVER_PARAMETERS::contains), problem);
            } catch (IllegalArgumentException ex) {
                // The database type may have changed since the report was saved.
                return new Row(report, false, ex.getMessage());
            }
        }).toList();
    }

    @Transactional(readOnly = true)
    public Draft draft(Long id) {
        return Draft.of(find(id));
    }

    /**
     * Validates and stores a report.
     *
     * @throws IllegalArgumentException with a Persian message when the definition is not acceptable
     */
    @Transactional
    public void save(Draft draft, String username) {
        String title = text(draft.title(), 150, "عنوان گزارش");
        String description = text(draft.description(), 2000, "توضیح گزارش");
        List<ReportParameter> parameters = parameters(draft);
        if (draft.maxRows() != null && (draft.maxRows() < 1 || draft.maxRows() > database.maxRows())) {
            throw new IllegalArgumentException("حداکثر ردیف نمایشی باید بین ۱ و " + database.maxRows() + " باشد.");
        }
        List<String> totals = totals(draft);
        reports.findByTitle(title).filter(other -> !other.getId().equals(draft.id())).ifPresent(other -> {
            throw new IllegalArgumentException("گزارش دیگری با این عنوان وجود دارد.");
        });
        DataReport report = draft.id() == null ? new DataReport() : find(draft.id());
        report.setTitle(title);
        report.setDescription(description);
        report.setSqlText(draft.sqlText().strip());
        report.setParameters(ReportParameters.toJson(parameters));
        report.setMaxRows(draft.maxRows());
        report.setTotalColumns(totals.isEmpty() ? null : String.join("\n", totals));
        report.setEnabled(draft.enabled());
        report.setChatBots(new HashSet<>(chatBots.findAllById(draft.chatbotIds())));
        report.setDepartments(new HashSet<>(departments.findAllById(draft.departmentIds())));
        report.setUpdatedBy(username);
        report.setUpdatedAt(LocalDateTime.now());
        reports.save(report);
        log.info("Report saved: id={}, enabled={}, chatbots={}, departments={}, by={}", report.getId(),
                report.isEnabled(), draft.chatbotIds().size(), draft.departmentIds().size(), username);
    }

    /** Enables or disables a report without changing its definition. */
    @Transactional
    public boolean toggle(Long id, String username) {
        DataReport report = find(id);
        report.setEnabled(!report.isEnabled());
        report.setUpdatedBy(username);
        report.setUpdatedAt(LocalDateTime.now());
        log.info("Report toggled: id={}, enabled={}, by={}", id, report.isEnabled(), username);
        return report.isEnabled();
    }

    /** Deletes the definition. Its audit entries stay. */
    @Transactional
    public void delete(Long id, String username) {
        reports.delete(find(id));
        log.info("Report deleted: id={}, by={}", id, username);
    }

    /**
     * Runs an unsaved definition with values typed by the administrator. The row filter uses the codes of the
     * chosen department and its descendants, so a restriction can be tried before the report is published.
     *
     * @throws IllegalArgumentException when the definition or a value is not acceptable
     * @throws ReportUnavailableException when the database refuses the query. The message is for administrators only
     */
    public ReportResult trial(Draft draft, Map<String, String> suggested, Long departmentId, User actor) {
        if (!database.isEnabled()) {
            throw new IllegalArgumentException("دیتابیس گزارش‌ها در تنظیمات برنامه فعال نیست.");
        }
        List<ReportParameter> parameters = parameters(draft);
        ReportSql.Parsed sql = ReportSql.parse(draft.sqlText(), database.type());
        ReportValues values = ReportValues.read(parameters, suggested, null);
        if (!values.questions().isEmpty()) {
            throw new IllegalArgumentException("مقدار این موارد خالی یا نادرست است: " + String.join("، ", values.questions()));
        }
        Collection<Department> scope = access.scope(actor);
        if (departmentId != null) {
            List<Department> all = departments.findAll();
            scope = com.hnp.privatechatbot.util.DepartmentHierarchyUtil.expandWithDescendants(
                    all.stream().filter(d -> d.getId().equals(departmentId)).toList(), all, true);
        }
        Map<String, ReportDatabase.Binding> server = access.serverValues(actor, scope);
        if (ReportAnswerService.missingDepartmentCode(sql, server)) {
            throw new IllegalArgumentException("برای این واحد کد گزارش ثبت نشده است. آن را در صفحهٔ واحدهای سازمانی وارد کنید.");
        }
        String title = draft.title() == null || draft.title().isBlank() ? "گزارش ذخیره‌نشده" : draft.title().strip();
        ReportResult result = runner.run(new ReportRunner.Origin(draft.id(), title.length() > 150 ? title.substring(0, 150) : title,
                actor.getUsername(), null), sql, server, values, Math.min(TRIAL_ROWS, database.rowLimit(draft.maxRows())),
                totals(draft));
        if (!result.invalidTotals().isEmpty()) {
            throw new IllegalArgumentException("این ستون‌ها در نتیجه نیستند یا عدد ندارند و جمع زده نمی‌شوند: "
                    + String.join("، ", result.invalidTotals()));
        }
        return result;
    }

    /** Audit entries, newest first. */
    public PageView<DataReportRun> runs(String query, int page) {
        return PageView.load(query, page, pageable -> runs.search(query, pageable));
    }

    private DataReport find(Long id) {
        return reports.findForAdmin(id).orElseThrow(() -> new IllegalArgumentException("گزارش پیدا نشد."));
    }

    /** The definitions must cover exactly the placeholders of the query, apart from the ones the server fills. */
    private List<ReportParameter> parameters(Draft draft) {
        ReportSql.Parsed sql = ReportSql.parse(draft.sqlText(), database.type());
        Set<String> used = new LinkedHashSet<>(sql.parameters());
        used.removeAll(ReportSql.SERVER_PARAMETERS);
        if (used.size() > MAX_PARAMETERS) {
            throw new IllegalArgumentException("تعداد پارامترها بیش از " + MAX_PARAMETERS + " است.");
        }
        List<ReportParameter> defined = ReportParameters.fromJson(draft.parameters());
        List<ReportParameter> result = new ArrayList<>();
        Set<String> labels = new HashSet<>();
        for (String name : used) {
            if (!NAME.matcher(name).matches()) {
                throw new IllegalArgumentException("نام پارامتر " + name + " بیش از اندازه بلند است.");
            }
            ReportParameter parameter = defined.stream().filter(p -> p.name().equals(name)).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("مشخصات پارامتر " + name + " وارد نشده است."));
            if (parameter.label().length() > 80 || parameter.hint().length() > 300
                    || parameter.allowed().size() > 100) {
                throw new IllegalArgumentException("مشخصات پارامتر " + name + " بیش از اندازه بلند است.");
            }
            if (!labels.add(parameter.label())) {
                throw new IllegalArgumentException("عنوان «" + parameter.label() + "» برای دو پارامتر تکرار شده است.");
            }
            if (parameter.type().isDate() && !parameter.allowed().isEmpty()) {
                throw new IllegalArgumentException("برای پارامتر تاریخ " + name + " مقدار مجاز تعریف نمی‌شود.");
            }
            if (parameter.multiple() && !parameter.type().allowsSeveral()) {
                throw new IllegalArgumentException("پارامتر " + name + " فقط با نوع «متن دقیق» یا «عدد» می‌تواند چند مقدار بگیرد.");
            }
            if (parameter.multiple() && !ReportSql.acceptsSeveral(sql, name)) {
                throw new IllegalArgumentException("پارامتر " + name + " چند مقدار می‌گیرد. آن را در کوئری به شکل IN (:" + name + ") بنویسید.");
            }
            if (parameter.type() == ReportParameter.Type.NUMBER
                    && !parameter.allowed().stream().allMatch(ReportValues::isNumber)) {
                throw new IllegalArgumentException("مقدارهای مجاز پارامتر " + name + " باید عدد باشند.");
            }
            result.add(parameter);
        }
        return result;
    }

    /** Column names typed one per line. The trial run tells whether they exist, because only the database knows. */
    private static List<String> totals(Draft draft) {
        List<String> names = draft.totalColumns() == null ? List.of()
                : draft.totalColumns().lines().map(String::strip).filter(line -> !line.isEmpty()).distinct().toList();
        if (names.size() > MAX_TOTALS || names.stream().anyMatch(name -> name.length() > 100)) {
            throw new IllegalArgumentException("برای جمع حداکثر " + MAX_TOTALS + " ستون با نام کوتاه‌تر از ۱۰۰ نویسه وارد کنید.");
        }
        return names;
    }

    private static String text(String value, int max, String label) {
        String text = value == null ? "" : value.strip();
        if (text.isEmpty() || text.length() > max) {
            throw new IllegalArgumentException(label + " باید بین ۱ و " + max + " نویسه باشد.");
        }
        return text;
    }
}
