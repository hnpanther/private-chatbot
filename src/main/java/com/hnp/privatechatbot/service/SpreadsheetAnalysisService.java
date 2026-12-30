package com.hnp.privatechatbot.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hnp.privatechatbot.dto.ReplyFile;
import com.hnp.privatechatbot.entity.AnalysisSnapshot;
import com.hnp.privatechatbot.entity.AttachmentState;
import com.hnp.privatechatbot.entity.ChatAttachment;
import com.hnp.privatechatbot.entity.ChatSession;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.repository.AnalysisSnapshotRepository;
import com.hnp.privatechatbot.repository.ChatAttachmentRepository;
import com.hnp.privatechatbot.service.spreadsheet.AnalysisPlan;
import com.hnp.privatechatbot.service.spreadsheet.AnalysisPlanner;
import com.hnp.privatechatbot.service.spreadsheet.AnalysisWorkbook;
import com.hnp.privatechatbot.service.spreadsheet.ReportRequest;
import com.hnp.privatechatbot.service.spreadsheet.SheetProfile;
import com.hnp.privatechatbot.service.spreadsheet.SpreadsheetCalculator;
import jakarta.persistence.EntityManager;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionOperations;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Verified totals for a private Excel or CSV file. The model does not calculate.
 * DuckDB is not used; every eligible row is aggregated in Java.
 */
@Service
public class SpreadsheetAnalysisService {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final List<AttachmentState> READY = List.of(AttachmentState.READY);

    private final ChatAttachmentRepository attachments;
    private final AnalysisSnapshotRepository snapshots;
    private final DocumentStorageService storage;
    private final TransactionOperations transactions;
    private final EntityManager entities;
    private final AnalysisReportService reports;

    @Value("${app.analysis.preview-rows:20}")
    private int previewRows = 20;

    @Value("${app.analysis.export-rows:5000}")
    private int exportRows = 5_000;

    @Value("${app.analysis.export-groups:5000}")
    private int exportGroups = 5_000;

    @Value("${app.analysis.max-rows:1000000}")
    private int maxRows = 1_000_000;

    @Value("${app.analysis.sample-rows:300}")
    private int sampleRows = 300;

    public SpreadsheetAnalysisService(ChatAttachmentRepository attachments,
                                      AnalysisSnapshotRepository snapshots,
                                      DocumentStorageService storage,
                                      TransactionOperations transactions,
                                      EntityManager entities,
                                      AnalysisReportService reports) {
        this.attachments = attachments;
        this.snapshots = snapshots;
        this.storage = storage;
        this.transactions = transactions;
        this.entities = entities;
        this.reports = reports;
    }

    /**
     * A verified answer, a clarification, or null when this turn is not a spreadsheet calculation.
     * Null leaves the normal chat path unchanged.
     */
    public String verifiedAnswer(User user, Long chatbotId, Long sessionId, Collection<String> attachmentIds, String question) {
        ReportRequest request = ReportRequest.parse(question);
        boolean calculation = isCalculation(question);
        if (request.requested() && !calculation) {
            // The word "report" alone is about a file only when this conversation has a calculation to export.
            boolean fileOutput = request.xlsx() || request.pdf() || request.confirm() || request.revision();
            if (!fileOutput && !hasCalculation(user, sessionId)) {
                return null;
            }
            return reports.describe(user, sessionId, null, request);
        }
        if (isExportOnly(question) && !calculation) {
            return exportLink(user, sessionId);
        }
        if (!calculation) {
            return null;
        }
        List<FileRef> files = transactions.execute(status -> loadFiles(user, chatbotId, sessionId, attachmentIds));
        if (files == null || files.isEmpty()) {
            return attachmentIds == null || attachmentIds.isEmpty() ? null
                    : "این محاسبه فقط برای فایل اکسل یا CSV انجام می‌شود.";
        }
        FileRef file = choose(files, question);
        if (file == null) {
            return "چند فایل جدولی در این گفتگو هست. نام فایل را بگویید: " + names(files);
        }
        try (InputStream in = storage.openStream(file.key())) {
            List<SheetProfile> sheets = SheetProfile.sample(in, file.extension(), sampleRows);
            AnalysisPlanner.Decision decision = AnalysisPlanner.decide(sheets, question);
            if (decision.clarification() != null) {
                return decision.clarification();
            }
            if (decision.plan() == null) {
                return null;
            }
            SheetProfile profile = sheets.stream()
                    .filter(sheet -> sheet.name().equals(decision.plan().sheet()))
                    .findFirst()
                    .orElse(sheets.get(0));
            SpreadsheetCalculator.Result result;
            try (InputStream again = storage.openStream(file.key())) {
                result = SpreadsheetCalculator.calculate(again, file.extension(), profile, decision.plan(), maxRows, exportGroups);
            }
            if (result.rowCapReached()) {
                return "محاسبه در سقف " + maxRows + " ردیف متوقف شد و جمع تأییدشده نیست.";
            }
            String id = UUID.randomUUID().toString();
            save(user, sessionId, file, id, decision.plan(), profile, result);
            String answer = render(file, profile, decision.plan(), result, id);
            if (request.requested()) {
                answer = answer + "\n\n" + reports.describe(user, sessionId, id, request);
            }
            return answer;
        } catch (IOException ex) {
            return "خواندن فایل برای محاسبه ممکن نشد.";
        }
    }

    private boolean hasCalculation(User user, Long sessionId) {
        return sessionId != null
                && snapshots.findFirstByOwnerAndSession_IdOrderByCreatedAtDesc(user, sessionId).isPresent();
    }

    /**
     * Builds the workbook from the stored plan, recalculates every eligible row, and refuses the
     * file when the new totals differ from the snapshot.
     */
    public ReplyFile export(User user, String snapshotId) {
        Saved saved = transactions.execute(status -> {
            AnalysisSnapshot row = snapshots.findByIdAndOwner(snapshotId, user)
                    .orElseThrow(() -> new IllegalArgumentException("محاسبه پیدا نشد"));
            ChatAttachment file = row.getAttachment();
            return new Saved(row.getPlanJson(), row.getResultJson(), file.getStorageKey(),
                    file.getFormat().getExtension(), file.getSha256(), row.getSha256(), file.getDisplayName());
        });
        if (saved == null || !saved.storedSha().equals(saved.snapshotSha())) {
            throw new IllegalArgumentException("فایل بعد از محاسبه عوض شده است");
        }
        try {
            AnalysisPlan plan = JSON.readValue(saved.planJson(), AnalysisPlan.class);
            JsonNode expected = JSON.readTree(saved.resultJson());
            // Read once into memory and verify actual byte SHA-256 against the snapshot digest before calculating/exporting (A24).
            byte[] rawBytes;
            try (InputStream in = storage.openStream(saved.key())) {
                rawBytes = in.readAllBytes();
            }
            String actualSha = sha256Hex(rawBytes);
            if (!actualSha.equalsIgnoreCase(saved.snapshotSha())) {
                throw new IllegalArgumentException("فایل بعد از محاسبه عوض شده است");
            }
            List<SheetProfile> sheets;
            try (InputStream in = new java.io.ByteArrayInputStream(rawBytes)) {
                sheets = SheetProfile.sample(in, saved.extension(), sampleRows);
            }
            SheetProfile profile = sheets.stream().filter(sheet -> sheet.name().equals(plan.sheet())).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("کاربرگ محاسبه پیدا نشد"));
            SpreadsheetCalculator.Result result;
            try (InputStream in = new java.io.ByteArrayInputStream(rawBytes)) {
                result = SpreadsheetCalculator.calculate(in, saved.extension(), profile, plan, maxRows, exportGroups);
            }
            if (!reconciles(expected, result)) {
                throw new IllegalArgumentException("جمع خروجی با محاسبهٔ ذخیره‌شده یکی نیست");
            }
            try (InputStream in = new java.io.ByteArrayInputStream(rawBytes)) {
                return AnalysisWorkbook.write(workbookName(saved.name()), profile, plan, result, in, saved.extension(), exportRows);
            }
        } catch (IOException ex) {
            throw new IllegalArgumentException("ساخت فایل خروجی ممکن نشد");
        }
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes);
            return java.util.HexFormat.of().formatHex(digest);
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    /** Downloads one ready report format. A failed PDF does not remove a ready workbook. */
    public ReplyFile exportReport(User user, String reportId, String format) {
        return reports.export(user, reportId, format);
    }

    /** Retries one failed format of the same report version and the same snapshot. */
    public String retryReport(User user, String reportId, String format) {
        return reports.retry(user, reportId, format);
    }

    private void save(User user, Long sessionId, FileRef file, String id, AnalysisPlan plan, SheetProfile profile,
                      SpreadsheetCalculator.Result result) {
        transactions.executeWithoutResult(status -> {
            AnalysisSnapshot row = new AnalysisSnapshot();
            row.setId(id);
            row.setOwner(entities.getReference(User.class, user.getId()));
            row.setAttachment(entities.getReference(ChatAttachment.class, file.id()));
            if (sessionId != null) {
                row.setSession(entities.getReference(ChatSession.class, sessionId));
            }
            row.setSha256(file.sha());
            row.setSheetName(plan.sheet());
            try {
                row.setPlanJson(JSON.writeValueAsString(plan));
                ObjectNode totals = JSON.createObjectNode();
                totals.put("inputRows", result.inputRows());
                totals.put("excludedRows", result.excludedRows());
                totals.put("duplicateRows", result.duplicateRows());
                totals.put("nullMeasures", result.nullMeasures());
                totals.put("eligibleRows", result.eligibleRows());
                totals.put("groupsTruncated", result.groupsTruncated());
                totals.put("firstSheetRow", result.firstSheetRow());
                totals.put("lastSheetRow", result.lastSheetRow());
                var grand = totals.putArray("grand");
                if (!result.groups().isEmpty()) {
                    result.groups().get(0).values().forEach(grand::add);
                }
                var labels = totals.putArray("labels");
                labels(plan, profile).forEach(labels::add);
                var definitions = totals.putArray("definitions");
                result.definitions().forEach(definitions::add);
                var groups = totals.putArray("groups");
                for (SpreadsheetCalculator.GroupLine line : result.groups()) {
                    if (line.key().isEmpty()) {
                        continue;
                    }
                    var node = groups.addObject();
                    node.put("key", line.key());
                    var values = node.putArray("values");
                    line.values().forEach(values::add);
                }
                row.setResultJson(JSON.writeValueAsString(totals));
            } catch (IOException ex) {
                throw new IllegalStateException("Cannot store the calculation", ex);
            }
            snapshots.save(row);
        });
    }

    private boolean reconciles(JsonNode expected, SpreadsheetCalculator.Result result) {
        if (expected.path("inputRows").asInt() != result.inputRows()) {
            return false;
        }
        if (expected.path("excludedRows").asInt() != result.excludedRows()) {
            return false;
        }
        if (result.groups().isEmpty()) {
            return expected.path("grand").isEmpty();
        }
        JsonNode grand = expected.path("grand");
        List<String> actual = result.groups().get(0).values();
        if (grand.size() != actual.size()) {
            return false;
        }
        for (int i = 0; i < actual.size(); i++) {
            if (!sameNumber(grand.get(i).asText(), actual.get(i))) {
                return false;
            }
        }
        return true;
    }

    private static boolean sameNumber(String left, String right) {
        try {
            return new BigDecimal(left).compareTo(new BigDecimal(right)) == 0;
        } catch (NumberFormatException ex) {
            return left.equals(right);
        }
    }

    private String render(FileRef file, SheetProfile profile, AnalysisPlan plan, SpreadsheetCalculator.Result result, String id) {
        StringBuilder out = new StringBuilder();
        out.append("محاسبه روی همهٔ ").append(result.eligibleRows()).append(" ردیف واجد شرایط انجام شد.\n");
        out.append("فایل: ").append(file.name());
        if (plan.sheet() != null && !plan.sheet().isBlank()) {
            out.append(" | کاربرگ: ").append(plan.sheet());
        }
        out.append("\nردیف ورودی: ").append(result.inputRows())
                .append(" | حذف‌شده با فیلتر: ").append(result.excludedRows())
                .append(" | ردیف تکراری (حفظ شد): ").append(result.duplicateRows())
                .append(" | مقدار خالی: ").append(result.nullMeasures()).append('\n');
        if (result.firstSheetRow() > 0) {
            out.append("ردیف کاربرگ ").append(result.firstSheetRow()).append(" تا ").append(result.lastSheetRow()).append('\n');
        }
        List<String> labels = labels(plan, profile);
        List<String> grand = result.groups().isEmpty() ? List.of() : result.groups().get(0).values();
        for (int i = 0; i < grand.size(); i++) {
            out.append(labels.get(i)).append(" = ").append(grand.get(i)).append('\n');
        }
        List<SpreadsheetCalculator.GroupLine> lines = result.groups().stream().filter(line -> !line.key().isEmpty()).toList();
        int shown = Math.min(previewRows, lines.size());
        if (shown > 0) {
            out.append("\n| گروه | ").append(String.join(" | ", labels)).append(" |\n");
            out.append("| --- | ").append(String.join(" | ", labels.stream().map(label -> "---").toList())).append(" |\n");
            for (int i = 0; i < shown; i++) {
                SpreadsheetCalculator.GroupLine line = lines.get(i);
                out.append("| ").append(line.key().replace("|", "/"))
                        .append(" | ").append(String.join(" | ", line.values())).append(" |\n");
            }
        }
        if (result.groupsTruncated() || lines.size() > shown) {
            out.append("\nاین پیش‌نمایش ").append(shown).append(" گروه از گروه‌های محاسبه‌شده است. جمع کل بالا همهٔ ردیف‌های واجد شرایط را شامل می‌شود.\n");
        }
        if (result.eligibleRows() > previewRows) {
            out.append("ردیف‌های جزئی در پاسخ نیامده‌اند. خروجی اکسل تا ")
                    .append(exportRows).append(" ردیف جزئی می‌سازد و اگر بیشتر باشد، برش را اعلام می‌کند.\n");
        }
        out.append("[خروجی اکسل](/api/chat/analysis/").append(id).append("/export)");
        return out.toString().strip();
    }

    private static List<String> labels(AnalysisPlan plan, SheetProfile profile) {
        List<String> labels = new ArrayList<>();
        for (AnalysisPlan.Measure measure : plan.measures()) {
            String name = switch (measure.fn()) {
                case COUNT -> "تعداد";
                case SUM -> "جمع";
                case AVG -> "میانگین";
                case MIN -> "کمینه";
                case MAX -> "بیشینه";
            };
            if (!measure.columnId().isBlank()) {
                for (SheetProfile.ColumnProfile column : profile.columns()) {
                    if (column.id().equals(measure.columnId())) {
                        name = name + " " + column.header();
                        if (!column.unit().isBlank()) {
                            name = name + " (" + column.unit() + ")";
                        }
                    }
                }
            }
            labels.add(name);
        }
        return labels;
    }

    private String exportLink(User user, Long sessionId) {
        if (sessionId == null) {
            return "محاسبه‌ای برای خروجی ذخیره نشده است.";
        }
        return transactions.execute(status -> snapshots.findFirstByOwnerAndSession_IdOrderByCreatedAtDesc(user, sessionId)
                .map(row -> "خروجی همان محاسبهٔ ذخیره‌شده: [خروجی اکسل](/api/chat/analysis/" + row.getId() + "/export)")
                .orElse("محاسبه‌ای برای خروجی ذخیره نشده است."));
    }

    private List<FileRef> loadFiles(User user, Long chatbotId, Long sessionId, Collection<String> attachmentIds) {
        LinkedHashMap<String, ChatAttachment> rows = new LinkedHashMap<>();
        List<String> requested = attachmentIds == null ? List.of()
                : attachmentIds.stream().filter(id -> id != null && !id.isBlank()).distinct().toList();
        if (!requested.isEmpty()) {
            List<ChatAttachment> found = attachments.findByOwnerAndIdIn(user, requested);
            if (found.size() != requested.size()) {
                throw new IllegalArgumentException("یک یا چند فایل پیدا نشد");
            }
            for (ChatAttachment row : found) {
                accept(row, sessionId, chatbotId);
                if (row.getState() == AttachmentState.READY && tabular(row)) {
                    rows.put(row.getId(), row);
                }
            }
            if (rows.isEmpty()) {
                return List.of();
            }
        } else if (sessionId != null) {
            for (ChatAttachment row : attachments.findReadyInSession(user, sessionId, READY)) {
                if (tabular(row) && chatbotId.equals(row.getChatBot().getId())) {
                    rows.put(row.getId(), row);
                }
            }
        }
        List<FileRef> refs = new ArrayList<>();
        for (ChatAttachment row : rows.values()) {
            refs.add(new FileRef(row.getId(), row.getDisplayName(), row.getFormat().getExtension(),
                    row.getStorageKey(), row.getSha256()));
        }
        return refs;
    }

    private static void accept(ChatAttachment row, Long sessionId, Long chatbotId) {
        if (row.getChatBot() == null || chatbotId == null || !chatbotId.equals(row.getChatBot().getId())) {
            throw new IllegalArgumentException("این فایل برای این چت‌بات نیست");
        }
        Long bound = row.getSession() == null ? null : row.getSession().getId();
        if (bound != null && (sessionId == null || !bound.equals(sessionId))) {
            throw new IllegalArgumentException("این فایل به گفتگوی دیگری وصل شده است");
        }
    }

    private static FileRef choose(List<FileRef> files, String question) {
        if (files.size() == 1) {
            return files.get(0);
        }
        String folded = SheetProfile.SheetText.fold(question);
        FileRef found = null;
        for (FileRef file : files) {
            if (folded.contains(SheetProfile.SheetText.fold(file.name()))) {
                if (found != null) {
                    return null;
                }
                found = file;
            }
        }
        return found;
    }

    private static String names(List<FileRef> files) {
        List<String> names = new ArrayList<>();
        for (FileRef file : files) {
            names.add(file.name());
        }
        return String.join("، ", names);
    }

    private static boolean tabular(ChatAttachment row) {
        if (row.getFormat() == null) {
            return false;
        }
        String extension = row.getFormat().getExtension().toLowerCase(Locale.ROOT);
        return "csv".equals(extension) || "tsv".equals(extension) || "xlsx".equals(extension);
    }

    private static boolean isCalculation(String question) {
        return AnalysisPlanner.decide(List.of(emptySheet()), question == null ? "" : question).plan() != null
                || clarificationOnProbe(question);
    }

    private static boolean clarificationOnProbe(String question) {
        AnalysisPlanner.Decision decision = AnalysisPlanner.decide(List.of(emptySheet()), question == null ? "" : question);
        return decision.clarification() != null;
    }

    private static boolean isExportOnly(String question) {
        return AnalysisPlanner.decide(List.of(), question == null ? "" : question).exportOnly();
    }

    private static SheetProfile emptySheet() {
        return new SheetProfile("", 0, false, List.of(new SheetProfile.ColumnProfile(
                "c0", 0, "مقدار", SheetProfile.Kind.DECIMAL, "", false, false, false)), false, false, "", "");
    }

    private static String workbookName(String displayName) {
        String base = displayName == null ? "analysis" : displayName.replaceAll("(?i)\\.(xlsx|csv|tsv)$", "");
        return base + "-calculated.xlsx";
    }

    private record FileRef(String id, String name, String extension, String key, String sha) {
    }

    private record Saved(String planJson, String resultJson, String key, String extension, String storedSha, String snapshotSha, String name) {
    }
}
