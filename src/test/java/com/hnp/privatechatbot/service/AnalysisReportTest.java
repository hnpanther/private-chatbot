package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.dto.ReplyFile;
import com.hnp.privatechatbot.entity.AnalysisReport;
import com.hnp.privatechatbot.entity.AnalysisSnapshot;
import com.hnp.privatechatbot.entity.ChatAttachment;
import com.hnp.privatechatbot.entity.ChatSession;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.repository.AnalysisReportRepository;
import com.hnp.privatechatbot.repository.AnalysisSnapshotRepository;
import com.hnp.privatechatbot.service.spreadsheet.AnalysisPlan;
import com.hnp.privatechatbot.service.spreadsheet.AnalysisPlanner;
import com.hnp.privatechatbot.service.spreadsheet.AnalysisReportDocument;
import com.hnp.privatechatbot.service.spreadsheet.AnalysisWorkbook;
import com.hnp.privatechatbot.service.spreadsheet.ReportRequest;
import com.hnp.privatechatbot.service.spreadsheet.SheetProfile;
import com.hnp.privatechatbot.service.spreadsheet.SpreadsheetCalculator;
import jakarta.persistence.EntityManager;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionOperations;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Reports are rendered from the stored calculation, with a separate state for each format. */
class AnalysisReportTest {

    private final AnalysisSnapshotRepository snapshots = mock(AnalysisSnapshotRepository.class);
    private final AnalysisReportRepository reports = mock(AnalysisReportRepository.class);
    private final TransactionOperations transactions = mock(TransactionOperations.class);
    private final EntityManager entities = mock(EntityManager.class);
    private final AtomicReference<AnalysisReport> stored = new AtomicReference<>();
    private final User user = new User();
    private final ChatSession session = new ChatSession();
    private AnalysisSnapshot snapshot;
    private AnalysisReportService service;

    @BeforeEach
    void setUp() {
        AnalysisReportDocument.failNextPdf = false;
        user.setId(1L);
        user.setUsername("alice");
        session.setId(9L);
        snapshot = snapshot("snap-1", planJson(false), resultJson(10, false, "100"));
        service = new AnalysisReportService(snapshots, reports, transactions, entities);
        lenient().when(transactions.execute(any())).thenAnswer(invocation -> {
            TransactionCallback<Object> callback = invocation.getArgument(0);
            return callback.doInTransaction(new SimpleTransactionStatus());
        });
        lenient().doAnswer(invocation -> {
            Consumer<TransactionStatus> action = invocation.getArgument(0);
            action.accept(new SimpleTransactionStatus());
            return null;
        }).when(transactions).executeWithoutResult(any());
        lenient().when(entities.getReference(any(), any())).thenAnswer(invocation -> {
            Class<?> type = invocation.getArgument(0);
            if (type == User.class) {
                return user;
            }
            if (type == ChatSession.class) {
                return session;
            }
            if (type == AnalysisSnapshot.class) {
                return snapshot;
            }
            AnalysisReport prior = new AnalysisReport();
            prior.setId(invocation.getArgument(1).toString());
            return prior;
        });
        lenient().when(reports.save(any())).thenAnswer(invocation -> {
            AnalysisReport row = invocation.getArgument(0);
            stored.set(row);
            return row;
        });
        lenient().when(reports.findByIdAndOwner(anyString(), eq(user))).thenAnswer(invocation -> {
            AnalysisReport row = stored.get();
            return row != null && row.getId().equals(invocation.getArgument(0)) ? Optional.of(row) : Optional.empty();
        });
        lenient().when(snapshots.findByIdAndOwner("snap-1", user)).thenReturn(Optional.of(snapshot));
        lenient().when(reports.findFirstByOwnerAndSnapshot_IdOrderByVersionDesc(user, "snap-1")).thenReturn(Optional.empty());
        lenient().when(reports.findFirstByOwnerAndSession_IdOrderByCreatedAtDesc(user, 9L)).thenReturn(Optional.empty());
    }

    @AfterEach
    void tearDown() {
        AnalysisReportDocument.failNextPdf = false;
    }

    @Test
    void periodKeepsOnlyInclusiveRowsAndTheWorkbookAgrees() throws Exception {
        String csv = """
                تاریخ,منطقه,مبلغ
                2024-01-15,شمال,10
                2024-02-15,جنوب,20
                2024-07-01,شمال,40
                """;
        byte[] bytes = csv.getBytes(StandardCharsets.UTF_8);
        SheetProfile profile = SheetProfile.sample(new ByteArrayInputStream(bytes), "csv", 300).get(0);
        AnalysisPlanner.Decision decision = AnalysisPlanner.decide(java.util.List.of(profile),
                "جمع مبلغ را بر اساس منطقه از 2024-01-01 تا 2024-03-01 حساب کن");
        assertThat(decision.plan()).isNotNull();
        assertThat(decision.plan().groupColumnIds()).containsExactly("c1");
        assertThat(decision.plan().filters()).contains(
                new AnalysisPlan.Filter("c0", AnalysisPlan.Op.GTE, "2024-01-01"),
                new AnalysisPlan.Filter("c0", AnalysisPlan.Op.LTE, "2024-03-01"));
        SpreadsheetCalculator.Result result = SpreadsheetCalculator.calculate(
                new ByteArrayInputStream(bytes), "csv", profile, decision.plan(), 1000, 100);
        assertThat(result.excludedRows()).isEqualTo(1);
        assertThat(new BigDecimal(result.groups().get(0).values().get(0))).isEqualByComparingTo("30");
        ReplyFile file = AnalysisWorkbook.write("sales.xlsx", profile, decision.plan(), result,
                new ByteArrayInputStream(bytes), "csv", 50);
        try (XSSFWorkbook workbook = new XSSFWorkbook(new ByteArrayInputStream(file.bytes()))) {
            assertThat(cellText(workbook.getSheet("Details"))).doesNotContain("40").doesNotContain("2024-07-01");
        }
    }

    @Test
    void ambiguousDatesAreNotForcedIntoAPeriod() throws Exception {
        String csv = """
                تاریخ,مبلغ
                01/02/2024,10
                03/04/2024,20
                """;
        SheetProfile profile = SheetProfile.sample(new ByteArrayInputStream(csv.getBytes(StandardCharsets.UTF_8)), "csv", 300).get(0);
        AnalysisPlanner.Decision decision = AnalysisPlanner.decide(java.util.List.of(profile),
                "جمع مبلغ از 2024-01-01 تا 2024-06-01");
        assertThat(decision.plan()).isNull();
        assertThat(decision.clarification()).contains("مبهم");
    }

    @Test
    void workbookAndPdfShareTheSnapshotAndLeaveInterpretationEmpty() throws Exception {
        String answer = service.describe(user, 9L, "snap-1", ReportRequest.parse("گزارش اکسل و پی‌دی‌اف"));

        AnalysisReport row = stored.get();
        assertThat(row.getVersion()).isEqualTo(1);
        assertThat(row.getXlsxState()).isEqualTo(AnalysisReport.READY);
        assertThat(row.getPdfState()).isEqualTo(AnalysisReport.READY);
        assertThat(answer).contains("نسخهٔ 1").contains("snap-1");
        ReplyFile xlsx = service.export(user, row.getId(), "xlsx");
        try (XSSFWorkbook workbook = new XSSFWorkbook(new ByteArrayInputStream(xlsx.bytes()))) {
            assertThat(workbook.getSheet("Summary")).isNotNull();
            assertThat(workbook.getSheet("Monthly Sales")).isNotNull();
            assertThat(workbook.getSheet("Details")).isNotNull();
            assertThat(workbook.getSheet("Methodology")).isNotNull();
            assertThat(workbook.getSheet("Summary").getRow(0).getCell(2).getStringCellValue()).isEqualTo("100");
            assertThat(workbook.getSheet("Summary").getRow(9).getCell(1).getStringCellValue()).isEqualTo("none");
            assertThat(workbook.getSheet("Summary").getCTWorksheet().getSheetViews().getSheetViewArray(0).getRightToLeft()).isTrue();
            Cell command = find(workbook.getSheet("Details"), "=cmd");
            assertThat(command.getCellType()).isEqualTo(CellType.STRING);
            assertThat(command.getStringCellValue()).isEqualTo("=cmd");
            assertNoFormulas(workbook);
        }
        ReplyFile pdf = service.export(user, row.getId(), "pdf");
        try (PDDocument document = Loader.loadPDF(pdf.bytes())) {
            String text = new PDFTextStripper().getText(document);
            assertThat(text).contains("snap-1").contains("total 100").contains("interpretation none");
            assertThat(text).doesNotContain("999");
        }
    }

    @Test
    void pdfFailureKeepsTheWorkbookAndRetryDoesNotReplaceTheVersion() throws Exception {
        AnalysisReportDocument.failNextPdf = true;
        service.describe(user, 9L, "snap-1", ReportRequest.parse("گزارش اکسل و پی‌دی‌اف"));
        AnalysisReport row = stored.get();
        assertThat(row.getXlsxState()).isEqualTo(AnalysisReport.READY);
        assertThat(row.getPdfState()).isEqualTo(AnalysisReport.FAILED);
        assertThat(row.getVersion()).isEqualTo(1);
        ReplyFile xlsx = service.export(user, row.getId(), "xlsx");
        assertThat(xlsx.filename()).isEqualTo("report-v1.xlsx");
        try (XSSFWorkbook workbook = new XSSFWorkbook(new ByteArrayInputStream(xlsx.bytes()))) {
            assertThat(workbook.getSheet("Summary").getRow(0).getCell(2).getStringCellValue()).isEqualTo("100");
        }

        AnalysisReportDocument.failNextPdf = false;
        String retried = service.retry(user, row.getId(), "pdf");
        assertThat(row.getVersion()).isEqualTo(1);
        assertThat(row.getPdfState()).isEqualTo(AnalysisReport.READY);
        assertThat(row.getXlsxState()).isEqualTo(AnalysisReport.READY);
        assertThat(retried).contains("نسخهٔ 1").doesNotContain("نسخهٔ 2");
        ReplyFile pdf = service.export(user, row.getId(), "pdf");
        try (PDDocument document = Loader.loadPDF(pdf.bytes())) {
            assertThat(new PDFTextStripper().getText(document)).contains("total 100").contains("snap-1");
        }
    }

    @Test
    void revisionKeepsThePreviousReportAndTheSameSnapshot() {
        AnalysisReport previous = readyReport("rep-1");
        when(reports.findFirstByOwnerAndSession_IdOrderByCreatedAtDesc(user, 9L)).thenReturn(Optional.of(previous));
        when(reports.findFirstByOwnerAndSnapshot_IdOrderByVersionDesc(user, "snap-1")).thenReturn(Optional.of(previous));

        String answer = service.describe(user, 9L, null, ReportRequest.parse("نسخه جدید گزارش"));

        assertThat(previous.getVersion()).isEqualTo(1);
        assertThat(previous.getXlsxState()).isEqualTo(AnalysisReport.READY);
        AnalysisReport created = stored.get();
        assertThat(created.getId()).isNotEqualTo("rep-1");
        assertThat(created.getVersion()).isEqualTo(2);
        assertThat(created.getPrior().getId()).isEqualTo("rep-1");
        assertThat(created.getSnapshot().getId()).isEqualTo("snap-1");
        assertThat(answer).contains("نسخهٔ 2").contains("نسخهٔ قبلی: rep-1").contains("snap-1");
    }

    @Test
    void repeatedRequestReusesTheReadyVersion() {
        AnalysisReport previous = readyReport("rep-1");
        when(reports.findFirstByOwnerAndSnapshot_IdOrderByVersionDesc(user, "snap-1")).thenReturn(Optional.of(previous));

        String answer = service.describe(user, 9L, "snap-1", ReportRequest.parse("گزارش اکسل و پی‌دی‌اف"));

        assertThat(answer).contains("همان نسخهٔ 1");
        verify(reports, never()).save(any());
    }

    @Test
    void largeReportWaitsForConfirmation() {
        snapshot = snapshot("snap-1", planJson(false), resultJson(6_000, false, "100"));
        when(snapshots.findByIdAndOwner("snap-1", user)).thenReturn(Optional.of(snapshot));

        String answer = service.describe(user, 9L, "snap-1", ReportRequest.parse("گزارش پی‌دی‌اف"));

        assertThat(answer).contains("قبل از ساخت فایل").contains("6000").contains("تأیید گزارش");
        assertThat(answer).doesNotContain("/export");
        verify(reports, never()).save(any());
    }

    @Test
    void differentPeriodDoesNotRecalculate() {
        String answer = service.describe(user, 9L, "snap-1",
                ReportRequest.parse("گزارش پی‌دی‌اف از 2024-01-01 تا 2024-06-01"));

        assertThat(answer).contains("دوباره حساب نمی‌شود");
        verify(reports, never()).save(any());
    }

    @Test
    void plainExcelDownloadIsNotAReport() {
        assertThat(ReportRequest.parse("خروجی اکسل").requested()).isFalse();
        assertThat(ReportRequest.parse("گزارش").clarification()).contains("کدام خروجی");
        assertThat(ReportRequest.parse("گزارش پی‌دی‌اف از 2024-06-01 تا 2024-01-01").clarification()).contains("نامعتبر");
    }

    @Test
    void missingReportDoesNotRevealWhetherItExists() {
        assertThatThrownBy(() -> service.export(user, "missing", "pdf"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("گزارش پیدا نشد");
    }

    private AnalysisReport readyReport(String id) {
        AnalysisReport row = new AnalysisReport();
        row.setId(id);
        row.setVersion(1);
        row.setLanguage("fa");
        row.setXlsxState(AnalysisReport.READY);
        row.setPdfState(AnalysisReport.READY);
        row.setSnapshot(snapshot);
        row.setOwner(user);
        return row;
    }

    private static AnalysisSnapshot snapshot(String id, String plan, String result) {
        ChatAttachment attachment = new ChatAttachment();
        attachment.setDisplayName("sales.csv");
        AnalysisSnapshot row = new AnalysisSnapshot();
        row.setId(id);
        row.setSha256("abc123");
        row.setSheetName("فروش");
        row.setPlanJson(plan);
        row.setResultJson(result);
        row.setAttachment(attachment);
        return row;
    }

    private static String planJson(boolean withPeriod) {
        String filters = withPeriod
                ? "[{\"columnId\":\"c0\",\"op\":\"GTE\",\"value\":\"2024-01-01\"},{\"columnId\":\"c0\",\"op\":\"LTE\",\"value\":\"2024-03-01\"}]"
                : "[]";
        return "{\"sheet\":\"فروش\",\"groupColumnIds\":[\"c1\"],\"measures\":[{\"fn\":\"SUM\",\"columnId\":\"c3\"}],\"filters\":"
                + filters + "}";
    }

    private static String resultJson(int eligible, boolean truncated, String total) {
        return "{\"inputRows\":" + eligible + ",\"excludedRows\":0,\"duplicateRows\":0,\"nullMeasures\":0,"
                + "\"eligibleRows\":" + eligible + ",\"groupsTruncated\":" + truncated
                + ",\"firstSheetRow\":2,\"lastSheetRow\":11,\"labels\":[\"جمع مبلغ\"],\"grand\":[\"" + total + "\"],"
                + "\"groups\":[{\"key\":\"شمال\",\"values\":[\"60\"]},{\"key\":\"=cmd\",\"values\":[\"40\"]}],"
                + "\"definitions\":[\"SUM exact\"]}";
    }

    private static String cellText(org.apache.poi.ss.usermodel.Sheet sheet) {
        StringBuilder text = new StringBuilder();
        for (Row row : sheet) {
            for (Cell cell : row) {
                text.append(' ').append(cell);
            }
        }
        return text.toString();
    }

    private static Cell find(org.apache.poi.ss.usermodel.Sheet sheet, String value) {
        for (Row row : sheet) {
            for (Cell cell : row) {
                if (cell.getCellType() == CellType.STRING && value.equals(cell.getStringCellValue())) {
                    return cell;
                }
            }
        }
        throw new AssertionError("Missing cell " + value);
    }

    private static void assertNoFormulas(XSSFWorkbook workbook) {
        for (int i = 0; i < workbook.getNumberOfSheets(); i++) {
            for (Row row : workbook.getSheetAt(i)) {
                for (Cell cell : row) {
                    assertThat(cell.getCellType()).isNotEqualTo(CellType.FORMULA);
                }
            }
        }
    }
}
