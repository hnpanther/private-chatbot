package com.hnp.privatechatbot.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hnp.privatechatbot.dto.ReplyFile;
import com.hnp.privatechatbot.entity.AnalysisReport;
import com.hnp.privatechatbot.entity.AnalysisSnapshot;
import com.hnp.privatechatbot.entity.ChatSession;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.repository.AnalysisReportRepository;
import com.hnp.privatechatbot.repository.AnalysisSnapshotRepository;
import com.hnp.privatechatbot.service.spreadsheet.AnalysisPlan;
import com.hnp.privatechatbot.service.spreadsheet.AnalysisReportDocument;
import com.hnp.privatechatbot.service.spreadsheet.ReportRequest;
import jakarta.persistence.EntityManager;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionOperations;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Publishes a workbook and a PDF from one immutable calculation.
 * Rendering never opens the source file, and a failed format does not change the other one.
 */
@Service
@Slf4j
public class AnalysisReportService {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PERIOD_MISMATCH =
            "این گزارش از محاسبهٔ ذخیره‌شده ساخته می‌شود و بازهٔ جدید روی فایل دوباره حساب نمی‌شود. برای بازهٔ تازه، جمع را با همان بازه بخواهید.";

    private final AnalysisSnapshotRepository snapshots;
    private final AnalysisReportRepository reports;
    private final TransactionOperations transactions;
    private final EntityManager entities;

    @Value("${app.analysis.report-confirm-rows:5000}")
    private int confirmRows = 5_000;

    public AnalysisReportService(AnalysisSnapshotRepository snapshots,
                                 AnalysisReportRepository reports,
                                 TransactionOperations transactions,
                                 EntityManager entities) {
        this.snapshots = snapshots;
        this.reports = reports;
        this.transactions = transactions;
        this.entities = entities;
    }

    /**
     * Chat answer for a report request. {@code snapshotId} is the calculation just stored, or null to use the
     * latest one in the session. A revision with a null snapshot reuses the snapshot of the previous report.
     */
    public String describe(User user, Long sessionId, String snapshotId, ReportRequest request) {
        if (request.clarification() != null) {
            return request.clarification();
        }
        boolean revising = request.revision() && snapshotId == null;
        Located located = locate(user, sessionId, snapshotId, revising);
        if (located == null) {
            return revising ? "گزارشی برای نسخه‌گذاری نیست." : "محاسبه‌ای برای گزارش ذخیره نشده است.";
        }
        if (!samePeriod(located.frozen().planJson(), request)) {
            return PERIOD_MISMATCH;
        }
        ReportViewParts parts;
        try {
            parts = parts(located.frozen());
        } catch (IOException ex) {
            return "خواندن محاسبهٔ ذخیره‌شده ممکن نشد.";
        }
        SavedReport latest = located.latest();
        if (!revising && reusable(latest, request)) {
            return statusText(latest, located.frozen(), parts, true);
        }
        if (!revising && retryable(latest, request)) {
            return retryExisting(user, latest, located.frozen(), parts, request);
        }
        if (latest == null && !request.confirm() && !revising && large(parts)) {
            return preview(located.frozen(), parts, request);
        }
        return create(user, sessionId, located, parts, request);
    }

    /** Downloads one ready format. The other format is left untouched when this render fails. */
    public ReplyFile export(User user, String reportId, String format) {
        String kind = kind(format);
        Loaded loaded = load(user, reportId);
        if (loaded == null) {
            throw new IllegalArgumentException("گزارش پیدا نشد");
        }
        String state = "pdf".equals(kind) ? loaded.saved().pdfState() : loaded.saved().xlsxState();
        if (!AnalysisReport.READY.equals(state)) {
            throw new IllegalArgumentException("این فرمت آماده نیست");
        }
        try {
            ReportViewParts parts = parts(loaded.frozen());
            AnalysisReportDocument.ReportView view = view(loaded.frozen(), loaded.saved(), parts);
            return "pdf".equals(kind) ? AnalysisReportDocument.pdf(view) : AnalysisReportDocument.xlsx(view);
        } catch (RuntimeException | IOException ex) {
            markFailed(user, reportId, kind);
            throw new IllegalArgumentException("ساخت فایل گزارش ممکن نشد");
        }
    }

    /**
     * Renders a failed format again from the same snapshot and version.
     * A format that is already ready is not written again.
     */
    public String retry(User user, String reportId, String format) {
        String kind = kind(format);
        Loaded loaded = load(user, reportId);
        if (loaded == null) {
            throw new IllegalArgumentException("گزارش پیدا نشد");
        }
        String state = "pdf".equals(kind) ? loaded.saved().pdfState() : loaded.saved().xlsxState();
        if (AnalysisReport.READY.equals(state)) {
            try {
                return statusText(loaded.saved(), loaded.frozen(), parts(loaded.frozen()), true);
            } catch (IOException ex) {
                throw new IllegalArgumentException("خواندن محاسبهٔ ذخیره‌شده ممکن نشد.");
            }
        }
        if (!AnalysisReport.FAILED.equals(state)) {
            throw new IllegalArgumentException("این فرمت در این نسخه درخواست نشده است");
        }
        ReportRequest request = new ReportRequest(true, false, true, "xlsx".equals(kind), "pdf".equals(kind),
                loaded.saved().language(), null, null, null);
        try {
            return retryExisting(user, loaded.saved(), loaded.frozen(), parts(loaded.frozen()), request);
        } catch (IOException ex) {
            throw new IllegalArgumentException("خواندن محاسبهٔ ذخیره‌شده ممکن نشد.");
        }
    }

    private String create(User user, Long sessionId, Located located, ReportViewParts parts, ReportRequest request) {
        SavedReport latest = located.latest();
        int version = latest == null ? 1 : latest.version() + 1;
        String priorId = latest == null ? null : latest.id();
        String id = UUID.randomUUID().toString();
        AnalysisReportDocument.ReportView view = view(located.frozen(), version, priorId, request.language(), parts);
        Render xlsx = request.xlsx() ? render("xlsx", view) : Render.none();
        Render pdf = request.pdf() ? render("pdf", view) : Render.none();
        transactions.executeWithoutResult(status -> {
            AnalysisReport row = new AnalysisReport();
            row.setId(id);
            row.setOwner(entities.getReference(User.class, user.getId()));
            row.setSnapshot(entities.getReference(AnalysisSnapshot.class, located.frozen().id()));
            if (sessionId != null) {
                row.setSession(entities.getReference(ChatSession.class, sessionId));
            }
            row.setVersion(version);
            if (priorId != null) {
                row.setPrior(entities.getReference(AnalysisReport.class, priorId));
            }
            row.setLanguage(request.language());
            row.setXlsxState(xlsx.state());
            row.setPdfState(pdf.state());
            row.setXlsxFailure(xlsx.failure());
            row.setPdfFailure(pdf.failure());
            reports.save(row);
        });
        SavedReport saved = new SavedReport(id, located.frozen().id(), version, priorId, request.language(),
                xlsx.state(), pdf.state());
        String text = statusText(saved, located.frozen(), parts, false);
        if (located.earlierReportId() != null) {
            text = text + "\nگزارش قبلی " + located.earlierReportId()
                    + " روی محاسبهٔ " + located.earlierSnapshotId() + " سر جایش مانده است.";
        }
        return text;
    }

    private String retryExisting(User user, SavedReport latest, Frozen frozen, ReportViewParts parts, ReportRequest request) {
        AnalysisReportDocument.ReportView view = view(frozen, latest.version(), latest.priorId(), latest.language(), parts);
        String xlsxState = latest.xlsxState();
        String pdfState = latest.pdfState();
        String xlsxFailure = null;
        String pdfFailure = null;
        if (request.xlsx() && AnalysisReport.FAILED.equals(xlsxState)) {
            Render rendered = render("xlsx", view);
            xlsxState = rendered.state();
            xlsxFailure = rendered.failure();
        }
        if (request.pdf() && AnalysisReport.FAILED.equals(pdfState)) {
            Render rendered = render("pdf", view);
            pdfState = rendered.state();
            pdfFailure = rendered.failure();
        }
        String nextXlsx = xlsxState;
        String nextPdf = pdfState;
        String nextXlsxFailure = xlsxFailure;
        String nextPdfFailure = pdfFailure;
        SavedReport updated = transactions.execute(status -> {
            AnalysisReport row = reports.findByIdAndOwner(latest.id(), user)
                    .orElseThrow(() -> new IllegalArgumentException("گزارش پیدا نشد"));
            if (request.xlsx() && AnalysisReport.FAILED.equals(latest.xlsxState())) {
                row.setXlsxState(nextXlsx);
                row.setXlsxFailure(nextXlsxFailure);
            }
            if (request.pdf() && AnalysisReport.FAILED.equals(latest.pdfState())) {
                row.setPdfState(nextPdf);
                row.setPdfFailure(nextPdfFailure);
            }
            return copy(reports.save(row));
        });
        return statusText(updated, frozen, parts, false);
    }

    private void markFailed(User user, String reportId, String kind) {
        transactions.executeWithoutResult(status -> {
            AnalysisReport row = reports.findByIdAndOwner(reportId, user).orElse(null);
            if (row == null) {
                return;
            }
            if ("pdf".equals(kind)) {
                row.setPdfState(AnalysisReport.FAILED);
                row.setPdfFailure("render");
            } else {
                row.setXlsxState(AnalysisReport.FAILED);
                row.setXlsxFailure("render");
            }
            reports.save(row);
        });
    }

    private Render render(String kind, AnalysisReportDocument.ReportView view) {
        try {
            if ("pdf".equals(kind)) {
                AnalysisReportDocument.pdf(view);
            } else {
                AnalysisReportDocument.xlsx(view);
            }
            return Render.ready();
        } catch (RuntimeException ex) {
            log.warn("Report render failed: snapshot={}, format={}, error={}",
                    view.snapshotId(), kind, ex.getClass().getSimpleName());
            return Render.failed();
        }
    }

    private Located locate(User user, Long sessionId, String snapshotId, boolean revising) {
        return transactions.execute(status -> {
            AnalysisReport sessionReport = sessionId == null ? null
                    : reports.findFirstByOwnerAndSession_IdOrderByCreatedAtDesc(user, sessionId).orElse(null);
            AnalysisSnapshot snapshot;
            if (snapshotId != null) {
                snapshot = snapshots.findByIdAndOwner(snapshotId, user).orElse(null);
            } else if (revising) {
                if (sessionReport == null) {
                    return null;
                }
                snapshot = sessionReport.getSnapshot();
            } else {
                snapshot = sessionId == null ? null
                        : snapshots.findFirstByOwnerAndSession_IdOrderByCreatedAtDesc(user, sessionId).orElse(null);
            }
            if (snapshot == null) {
                return null;
            }
            Frozen frozen = freeze(snapshot);
            SavedReport latest = copy(reports.findFirstByOwnerAndSnapshot_IdOrderByVersionDesc(user, snapshot.getId()).orElse(null));
            String earlierId = null;
            String earlierSnapshot = null;
            if (sessionReport != null && sessionReport.getSnapshot() != null
                    && !snapshot.getId().equals(sessionReport.getSnapshot().getId())) {
                earlierId = sessionReport.getId();
                earlierSnapshot = sessionReport.getSnapshot().getId();
            }
            return new Located(frozen, latest, earlierId, earlierSnapshot);
        });
    }

    private Loaded load(User user, String reportId) {
        return transactions.execute(status -> {
            AnalysisReport row = reports.findByIdAndOwner(reportId, user).orElse(null);
            if (row == null || row.getSnapshot() == null) {
                return null;
            }
            return new Loaded(copy(row), freeze(row.getSnapshot()));
        });
    }

    private static boolean reusable(SavedReport latest, ReportRequest request) {
        if (latest == null || !request.language().equals(latest.language())) {
            return false;
        }
        if (request.xlsx() && !AnalysisReport.READY.equals(latest.xlsxState())) {
            return false;
        }
        if (request.pdf() && !AnalysisReport.READY.equals(latest.pdfState())) {
            return false;
        }
        return request.xlsx() || request.pdf();
    }

    private static boolean retryable(SavedReport latest, ReportRequest request) {
        if (latest == null || !request.language().equals(latest.language())) {
            return false;
        }
        boolean failed = false;
        if (request.xlsx()) {
            if (AnalysisReport.NONE.equals(latest.xlsxState())) {
                return false;
            }
            failed = failed || AnalysisReport.FAILED.equals(latest.xlsxState());
        }
        if (request.pdf()) {
            if (AnalysisReport.NONE.equals(latest.pdfState())) {
                return false;
            }
            failed = failed || AnalysisReport.FAILED.equals(latest.pdfState());
        }
        return failed;
    }

    private boolean large(ReportViewParts parts) {
        return parts.groupsTruncated() || parts.eligibleRows() > confirmRows;
    }

    private static boolean samePeriod(String planJson, ReportRequest request) {
        if (request.periodStart() == null) {
            return true;
        }
        try {
            AnalysisPlan plan = JSON.readValue(planJson, AnalysisPlan.class);
            String start = null;
            String end = null;
            for (AnalysisPlan.Filter filter : plan.filters()) {
                if (filter.op() == AnalysisPlan.Op.GTE) {
                    start = filter.value();
                }
                if (filter.op() == AnalysisPlan.Op.LTE) {
                    end = filter.value();
                }
            }
            return request.periodStart().equals(start) && request.periodEnd().equals(end);
        } catch (IOException ex) {
            return false;
        }
    }

    private String preview(Frozen frozen, ReportViewParts parts, ReportRequest request) {
        StringBuilder out = new StringBuilder();
        out.append("محدودهٔ گزارش، قبل از ساخت فایل:\n");
        out.append("محاسبه: ").append(frozen.id()).append('\n');
        out.append("ردیف واجد شرایط: ").append(parts.eligibleRows()).append('\n');
        out.append("بازه: ").append(parts.period().isBlank() ? "در این محاسبه بازه‌ای ذخیره نشده است" : parts.period()).append('\n');
        out.append("گروه‌بندی: ").append(parts.grouping().isBlank() ? "ندارد" : parts.grouping()).append('\n');
        out.append("جمع: ").append(parts.grand().isEmpty() ? "" : parts.grand().get(0)).append('\n');
        out.append("فرمت: ").append(formats(request)).append('\n');
        if (parts.groupsTruncated()) {
            out.append("فهرست گروه‌ها کامل نیست. جمع کل همهٔ ردیف‌های واجد شرایط را شامل می‌شود.\n");
        }
        out.append("این خروجی بزرگ است. برای ساخت فایل بنویسید: تأیید گزارش");
        return out.toString();
    }

    private static String statusText(SavedReport saved, Frozen frozen, ReportViewParts parts, boolean same) {
        StringBuilder out = new StringBuilder();
        out.append(same ? "همان نسخهٔ " : "نسخهٔ ").append(saved.version());
        out.append(" از محاسبهٔ ").append(frozen.id()).append('\n');
        if (saved.priorId() != null && !saved.priorId().isBlank()) {
            out.append("نسخهٔ قبلی: ").append(saved.priorId()).append('\n');
        }
        out.append("اکسل: ").append(stateLabel(saved.xlsxState())).append('\n');
        out.append("پی‌دی‌اف: ").append(stateLabel(saved.pdfState())).append('\n');
        if (AnalysisReport.READY.equals(saved.xlsxState())) {
            out.append("[خروجی اکسل گزارش](/api/chat/analysis/reports/").append(saved.id()).append("/export?format=xlsx)\n");
        }
        if (AnalysisReport.READY.equals(saved.pdfState())) {
            out.append("[خروجی پی‌دی‌اف گزارش](/api/chat/analysis/reports/").append(saved.id()).append("/export?format=pdf)\n");
        }
        if (AnalysisReport.FAILED.equals(saved.pdfState())) {
            out.append("ساخت پی‌دی‌اف ناموفق بود و اکسل، اگر آماده باشد، سر جایش مانده است.\n");
            out.append("[تلاش دوباره پی‌دی‌اف](/api/chat/analysis/reports/").append(saved.id()).append("/retry?format=pdf)\n");
        }
        if (AnalysisReport.FAILED.equals(saved.xlsxState())) {
            out.append("[تلاش دوباره اکسل](/api/chat/analysis/reports/").append(saved.id()).append("/retry?format=xlsx)\n");
        }
        return out.toString().strip();
    }

    private static String stateLabel(String state) {
        return switch (state) {
            case AnalysisReport.READY -> "آماده";
            case AnalysisReport.FAILED -> "ناموفق";
            default -> "درخواست نشده";
        };
    }

    private static String formats(ReportRequest request) {
        if (request.xlsx() && request.pdf()) {
            return "اکسل و پی‌دی‌اف";
        }
        if (request.pdf()) {
            return "پی‌دی‌اف";
        }
        return "اکسل";
    }

    private static String kind(String format) {
        String value = format == null ? "" : format.trim().toLowerCase(Locale.ROOT);
        if (!"xlsx".equals(value) && !"pdf".equals(value)) {
            throw new IllegalArgumentException("قالب فایل پشتیبانی نمی‌شود");
        }
        return value;
    }

    private static AnalysisReportDocument.ReportView view(Frozen frozen, SavedReport saved, ReportViewParts parts) {
        return view(frozen, saved.version(), saved.priorId(), saved.language(), parts);
    }

    private static AnalysisReportDocument.ReportView view(Frozen frozen, int version, String priorId, String language,
                                                          ReportViewParts parts) {
        return new AnalysisReportDocument.ReportView(frozen.id(), frozen.sha256(), frozen.fileName(), frozen.sheet(),
                version, priorId, language, parts.inputRows(), parts.excludedRows(), parts.duplicateRows(),
                parts.nullMeasures(), parts.eligibleRows(), parts.groupsTruncated(), parts.firstSheetRow(),
                parts.lastSheetRow(), parts.labels(), parts.grand(), parts.groups(), parts.definitions(),
                parts.period(), parts.grouping());
    }

    private static ReportViewParts parts(Frozen frozen) throws IOException {
        AnalysisPlan plan = JSON.readValue(frozen.planJson(), AnalysisPlan.class);
        JsonNode result = JSON.readTree(frozen.resultJson());
        int input = result.path("inputRows").asInt();
        int excluded = result.path("excludedRows").asInt();
        List<String> labels = texts(result.path("labels"));
        List<String> grand = texts(result.path("grand"));
        if (labels.isEmpty()) {
            labels = new ArrayList<>();
            for (int i = 0; i < Math.max(1, grand.size()); i++) {
                labels.add("value");
            }
        }
        List<AnalysisReportDocument.Group> groups = new ArrayList<>();
        for (JsonNode node : result.path("groups")) {
            groups.add(new AnalysisReportDocument.Group(node.path("key").asText(""), texts(node.path("values"))));
        }
        String start = null;
        String end = null;
        for (AnalysisPlan.Filter filter : plan.filters()) {
            if (filter.op() == AnalysisPlan.Op.GTE) {
                start = filter.value();
            }
            if (filter.op() == AnalysisPlan.Op.LTE) {
                end = filter.value();
            }
        }
        String period = start == null || end == null ? "" : start + " .. " + end;
        String grouping = String.join(", ", plan.groupColumnIds());
        return new ReportViewParts(input, excluded, result.path("duplicateRows").asInt(), result.path("nullMeasures").asInt(),
                result.path("eligibleRows").asInt(input - excluded), result.path("groupsTruncated").asBoolean(false),
                result.path("firstSheetRow").asInt(), result.path("lastSheetRow").asInt(), labels, grand, groups,
                texts(result.path("definitions")), period, grouping);
    }

    private static List<String> texts(JsonNode node) {
        List<String> values = new ArrayList<>();
        if (node != null && node.isArray()) {
            node.forEach(item -> values.add(item.asText("")));
        }
        return values;
    }

    private static Frozen freeze(AnalysisSnapshot row) {
        String name = row.getAttachment() == null ? "" : row.getAttachment().getDisplayName();
        return new Frozen(row.getId(), row.getSha256(), name, row.getSheetName(), row.getPlanJson(), row.getResultJson());
    }

    private static SavedReport copy(AnalysisReport row) {
        if (row == null) {
            return null;
        }
        String prior = row.getPrior() == null ? null : row.getPrior().getId();
        String snapshotId = row.getSnapshot() == null ? null : row.getSnapshot().getId();
        return new SavedReport(row.getId(), snapshotId, row.getVersion(), prior, row.getLanguage(),
                row.getXlsxState(), row.getPdfState());
    }

    private record Render(String state, String failure) {
        private static Render none() {
            return new Render(AnalysisReport.NONE, null);
        }

        private static Render ready() {
            return new Render(AnalysisReport.READY, null);
        }

        private static Render failed() {
            return new Render(AnalysisReport.FAILED, "render");
        }
    }

    private record Frozen(String id, String sha256, String fileName, String sheet, String planJson, String resultJson) {
    }

    private record SavedReport(String id, String snapshotId, int version, String priorId, String language,
                               String xlsxState, String pdfState) {
    }

    private record Located(Frozen frozen, SavedReport latest, String earlierReportId, String earlierSnapshotId) {
    }

    private record Loaded(SavedReport saved, Frozen frozen) {
    }

    private record ReportViewParts(int inputRows, int excludedRows, int duplicateRows, int nullMeasures, int eligibleRows,
                                   boolean groupsTruncated, int firstSheetRow, int lastSheetRow, List<String> labels,
                                   List<String> grand, List<AnalysisReportDocument.Group> groups, List<String> definitions,
                                   String period, String grouping) {
    }
}
