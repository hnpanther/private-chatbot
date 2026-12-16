package com.hnp.privatechatbot.service.spreadsheet;

import com.hnp.privatechatbot.dto.ReplyFile;
import com.ibm.icu.text.ArabicShaping;
import com.ibm.icu.text.ArabicShapingException;
import com.ibm.icu.text.Bidi;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.apache.poi.openxml4j.opc.TargetMode;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.XSSFCellStyle;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * Renders a workbook and a PDF from one stored calculation. Neither method reads a spreadsheet file.
 * Verified figures and the empty model-interpretation line are written as values, never formulas.
 */
public final class AnalysisReportDocument {

    private static final String FONT = "/static/fonts/vazirmatn/Vazirmatn-Regular.ttf";
    private static final int MAX_PDF_PAGES = 40;
    private static final int PDF_GROUPS = 20;
    private static final int CHART_BARS = 12;
    private static final float MARGIN = 48f;
    private static final float FONT_SIZE = 11f;
    private static final float LEADING = 16f;

    /**
     * Test seam. When set, the PDF renderer fails before any page is written.
     * Production code leaves this false.
     */
    public static volatile boolean failNextPdf;

    private AnalysisReportDocument() {
    }

    /** One stored group. The key is the original cell text. */
    public record Group(String key, List<String> values) {
    }

    /** Everything the renderers are allowed to see. There is no storage key and no source stream. */
    public record ReportView(
            String snapshotId,
            String sha256,
            String fileName,
            String sheet,
            int version,
            String priorId,
            String language,
            int inputRows,
            int excludedRows,
            int duplicateRows,
            int nullMeasures,
            int eligibleRows,
            boolean groupsTruncated,
            int firstSheetRow,
            int lastSheetRow,
            List<String> labels,
            List<String> grand,
            List<Group> groups,
            List<String> definitions,
            String period,
            String grouping) {

        public boolean persian() {
            return !"en".equals(language);
        }

        public String total() {
            return grand == null || grand.isEmpty() ? "" : grand.get(0);
        }
    }

    public static ReplyFile xlsx(ReportView view) {
        try (XSSFWorkbook workbook = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            XSSFCellStyle text = workbook.createCellStyle();
            text.setDataFormat(workbook.createDataFormat().getFormat("@"));
            text.setQuotePrefixed(true);
            writeSummary(workbook, view);
            writeMonthly(workbook, view, text);
            writeDetails(workbook, view, text);
            writeMethodology(workbook, view);
            workbook.write(out);
            byte[] bytes = out.toByteArray();
            verify(bytes, view);
            return new ReplyFile(bytes, "report-v" + view.version() + ".xlsx",
                    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        } catch (IOException ex) {
            throw new IllegalStateException("Workbook renderer failed", ex);
        }
    }

    public static ReplyFile pdf(ReportView view) {
        if (failNextPdf) {
            throw new IllegalStateException("PDF renderer failed");
        }
        try (PDDocument document = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PDFont font = loadFont(document);
            List<String> lines = narrative(view);
            int perPage = (int) ((PDRectangle.A4.getHeight() - (MARGIN * 2) - 24) / LEADING);
            int pages = Math.max(1, (lines.size() + perPage - 1) / perPage);
            if (!view.groups().isEmpty()) {
                pages++;
            }
            if (pages > MAX_PDF_PAGES) {
                throw new IllegalStateException("PDF renderer failed");
            }
            drawLines(document, font, lines, perPage, view.persian());
            if (!view.groups().isEmpty()) {
                drawChart(document, font, view);
            }
            stampPages(document, font);
            document.save(out);
            byte[] bytes = out.toByteArray();
            if (bytes.length < 5 || bytes[0] != '%' || bytes[1] != 'P' || bytes[2] != 'D' || bytes[3] != 'F') {
                throw new IllegalStateException("PDF renderer failed");
            }
            return new ReplyFile(bytes, "report-v" + view.version() + ".pdf", "application/pdf");
        } catch (IOException ex) {
            throw new IllegalStateException("PDF renderer failed", ex);
        }
    }

    private static List<String> narrative(ReportView view) {
        boolean fa = view.persian();
        List<String> lines = new ArrayList<>();
        lines.add(fa ? "خلاصه مدیریتی" : "Executive summary");
        lines.add(fa
                ? "این گزارش فقط از محاسبه ذخیره‌شده ساخته شده و فایل منبع دوباره خوانده نشده است."
                : "This report was built only from the stored calculation. The source file was not read again.");
        lines.add("eligible " + view.eligibleRows());
        lines.add("total " + view.total());
        lines.add(fa ? "ارقام کلیدی" : "Key figures");
        List<String> labels = view.labels();
        for (int i = 0; i < view.grand().size(); i++) {
            String label = i < labels.size() ? labels.get(i) : "value";
            lines.add(label);
            lines.add(view.grand().get(i));
        }
        lines.add(fa ? "جدول فشرده" : "Compact table");
        int shown = Math.min(PDF_GROUPS, view.groups().size());
        for (int i = 0; i < shown; i++) {
            Group group = view.groups().get(i);
            lines.add(group.key());
            lines.add(group.values().isEmpty() ? "" : group.values().get(0));
        }
        if (view.groups().size() > shown || view.groupsTruncated()) {
            lines.add(fa ? "این جدول همه گروه‌ها نیست." : "This table is not every group.");
        }
        lines.add(fa ? "منابع مجاز" : "Sources");
        lines.add(view.fileName() == null ? "" : view.fileName());
        lines.add("snapshot " + view.snapshotId());
        lines.add("sha256 " + view.sha256());
        if (view.priorId() != null && !view.priorId().isBlank()) {
            lines.add("prior " + view.priorId());
        }
        lines.add(fa ? "تفسیر مدل" : "Model interpretation");
        lines.add(fa ? "تفسیر مدل در این گزارش نیست." : "No model interpretation is stored in this report.");
        lines.add("interpretation none");
        return lines;
    }

    private static void writeSummary(XSSFWorkbook workbook, ReportView view) {
        XSSFSheet sheet = workbook.createSheet("Summary");
        sheet.setRightToLeft(view.persian());
        String total = view.total();
        row(sheet, 0, "grandTotal", total, total);
        row(sheet, 1, "snapshotId", view.snapshotId(), "");
        row(sheet, 2, "version", Integer.toString(view.version()), "");
        row(sheet, 3, "inputRows", Integer.toString(view.inputRows()), "");
        row(sheet, 4, "excludedRows", Integer.toString(view.excludedRows()), "");
        row(sheet, 5, "eligibleRows", Integer.toString(view.eligibleRows()), "");
        row(sheet, 6, "duplicateRows", Integer.toString(view.duplicateRows()), "");
        row(sheet, 7, "nullMeasures", Integer.toString(view.nullMeasures()), "");
        row(sheet, 8, "groupsTruncated", Boolean.toString(view.groupsTruncated()), "");
        row(sheet, 9, "modelInterpretation", "none", "none");
        sheet.createFreezePane(0, 1);
    }

    private static void writeMonthly(XSSFWorkbook workbook, ReportView view, XSSFCellStyle text) {
        XSSFSheet sheet = workbook.createSheet("Monthly Sales");
        sheet.setRightToLeft(view.persian());
        Row header = sheet.createRow(0);
        header.createCell(0, CellType.STRING).setCellValue("group");
        for (int i = 0; i < view.labels().size(); i++) {
            header.createCell(i + 1, CellType.STRING).setCellValue(view.labels().get(i));
        }
        int r = 1;
        for (Group group : view.groups()) {
            Row row = sheet.createRow(r++);
            writeText(row.createCell(0), group.key(), text);
            for (int c = 0; c < group.values().size(); c++) {
                writeMeasure(row.createCell(c + 1), group.values().get(c), text);
            }
        }
        if (r > 1) {
            int lastColumn = Math.max(0, view.labels().size());
            sheet.setAutoFilter(new CellRangeAddress(0, r - 1, 0, lastColumn));
        }
        sheet.createFreezePane(0, 1);
    }

    private static void writeDetails(XSSFWorkbook workbook, ReportView view, XSSFCellStyle text) {
        XSSFSheet sheet = workbook.createSheet("Details");
        sheet.setRightToLeft(view.persian());
        Row header = sheet.createRow(0);
        header.createCell(0, CellType.STRING).setCellValue("group");
        header.createCell(1, CellType.STRING).setCellValue("value");
        header.createCell(2, CellType.STRING).setCellValue("note");
        String note = "Stored group breakdown. Source rows were not read again.";
        int r = 1;
        for (Group group : view.groups()) {
            Row row = sheet.createRow(r++);
            writeText(row.createCell(0), group.key(), text);
            writeMeasure(row.createCell(1), group.values().isEmpty() ? "" : group.values().get(0), text);
            writeText(row.createCell(2), note, text);
        }
        sheet.createFreezePane(0, 1);
    }

    private static void writeMethodology(XSSFWorkbook workbook, ReportView view) {
        XSSFSheet sheet = workbook.createSheet("Methodology");
        sheet.setRightToLeft(view.persian());
        int line = 0;
        row(sheet, line++, "snapshot", view.snapshotId(), "");
        row(sheet, line++, "sha256", view.sha256() == null ? "" : view.sha256(), "");
        row(sheet, line++, "source", view.fileName() == null ? "" : view.fileName(), "");
        row(sheet, line++, "sheet", view.sheet() == null ? "" : view.sheet(), "");
        row(sheet, line++, "version", Integer.toString(view.version()), "");
        row(sheet, line++, "prior", view.priorId() == null ? "" : view.priorId(), "");
        row(sheet, line++, "period", view.period() == null ? "" : view.period(), "");
        row(sheet, line++, "grouping", view.grouping() == null ? "" : view.grouping(), "");
        row(sheet, line++, "rows", view.firstSheetRow() + ".." + view.lastSheetRow(), "");
        row(sheet, line++, "recalculated", "false", "");
        row(sheet, line++, "modelInterpretation", "none", "");
        for (String definition : view.definitions()) {
            row(sheet, line++, "definition", definition, "");
        }
    }

    private static void verify(byte[] bytes, ReportView view) throws IOException {
        try (XSSFWorkbook workbook = new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
            if (workbook.getSheet("Summary") == null || workbook.getSheet("Monthly Sales") == null
                    || workbook.getSheet("Details") == null || workbook.getSheet("Methodology") == null) {
                throw new IOException("Report workbook is missing a sheet");
            }
            XSSFSheet summary = workbook.getSheet("Summary");
            String actual = summary.getRow(0).getCell(2).getStringCellValue();
            if (!view.total().equals(actual)) {
                throw new IOException("Report total does not match the stored calculation");
            }
            String interpretation = summary.getRow(9).getCell(1).getStringCellValue();
            if (!"none".equals(interpretation)) {
                throw new IOException("Model interpretation was mixed into the verified total");
            }
            for (org.apache.poi.openxml4j.opc.PackageRelationship rel : workbook.getPackage().getRelationships()) {
                if (rel.getTargetMode() == TargetMode.EXTERNAL) {
                    throw new IOException("Report workbook gained an external link");
                }
            }
            for (org.apache.poi.ss.usermodel.Sheet sheet : workbook) {
                for (Row row : sheet) {
                    if (row == null) {
                        continue;
                    }
                    for (Cell cell : row) {
                        if (cell != null && cell.getCellType() == CellType.FORMULA) {
                            throw new IOException("Report workbook contains a formula");
                        }
                    }
                }
            }
        }
    }

    private static void writeMeasure(Cell cell, String value, XSSFCellStyle text) {
        if (value == null || value.isBlank()) {
            cell.setBlank();
            return;
        }
        if (value.charAt(0) == '=' || value.charAt(0) == '@' || looksLikeIdentifier(value)) {
            writeText(cell, value, text);
            return;
        }
        try {
            BigDecimal number = new BigDecimal(value);
            if (number.precision() > 15) {
                writeText(cell, value, text);
            } else {
                cell.setCellValue(number.doubleValue());
            }
        } catch (NumberFormatException ex) {
            writeText(cell, value, text);
        }
    }

    private static boolean looksLikeIdentifier(String value) {
        String digits = value.replace(" ", "");
        if (digits.length() > 1 && digits.charAt(0) == '0' && digits.chars().allMatch(Character::isDigit)) {
            return true;
        }
        return digits.length() > 15 && digits.chars().allMatch(Character::isDigit);
    }

    private static void writeText(Cell cell, String value, XSSFCellStyle text) {
        cell.setCellStyle(text);
        cell.setCellValue(value == null ? "" : value);
    }

    private static void row(XSSFSheet sheet, int index, String name, String value, String check) {
        Row row = sheet.createRow(index);
        row.createCell(0, CellType.STRING).setCellValue(name);
        row.createCell(1, CellType.STRING).setCellValue(value == null ? "" : value);
        row.createCell(2, CellType.STRING).setCellValue(check == null ? "" : check);
    }

    private static PDFont loadFont(PDDocument document) throws IOException {
        try (InputStream in = AnalysisReportDocument.class.getResourceAsStream(FONT)) {
            if (in == null) {
                throw new IllegalStateException("PDF renderer failed");
            }
            return PDType0Font.load(document, in, true);
        }
    }

    private static void drawLines(PDDocument document, PDFont font, List<String> lines, int perPage, boolean persian)
            throws IOException {
        PDPageContentStream stream = null;
        float y = 0;
        int onPage = 0;
        try {
            for (String line : lines) {
                if (stream == null || onPage >= perPage) {
                    if (stream != null) {
                        stream.close();
                    }
                    PDPage page = new PDPage(PDRectangle.A4);
                    document.addPage(page);
                    stream = new PDPageContentStream(document, page);
                    y = PDRectangle.A4.getHeight() - MARGIN;
                    onPage = 0;
                }
                String shown = printable(line);
                if (!shown.isBlank()) {
                    boolean rtl = persian && !ascii(shown);
                    String visual = rtl ? visual(shown) : shown;
                    float width = textWidth(font, visual);
                    float x = rtl ? PDRectangle.A4.getWidth() - MARGIN - width : MARGIN;
                    stream.beginText();
                    stream.setFont(font, FONT_SIZE);
                    stream.newLineAtOffset(Math.max(MARGIN, x), y);
                    stream.showText(visual);
                    stream.endText();
                }
                y -= LEADING;
                onPage++;
            }
        } finally {
            if (stream != null) {
                stream.close();
            }
        }
        if (document.getNumberOfPages() == 0) {
            document.addPage(new PDPage(PDRectangle.A4));
        }
    }

    /** Bars for the first stored measure. The height is the value, not a model graphic. */
    private static void drawChart(PDDocument document, PDFont font, ReportView view) throws IOException {
        PDPage page = new PDPage(PDRectangle.A4);
        document.addPage(page);
        int bars = Math.min(CHART_BARS, view.groups().size());
        BigDecimal max = BigDecimal.ONE;
        for (int i = 0; i < bars; i++) {
            BigDecimal value = firstNumber(view.groups().get(i));
            if (value.abs().compareTo(max) > 0) {
                max = value.abs();
            }
        }
        try (PDPageContentStream stream = new PDPageContentStream(document, page)) {
            stream.beginText();
            stream.setFont(font, FONT_SIZE);
            stream.newLineAtOffset(MARGIN, PDRectangle.A4.getHeight() - MARGIN);
            stream.showText(view.persian() ? visual("نمودار گروه‌ها") : "Group chart");
            stream.endText();
            float base = 120f;
            float gap = 36f;
            for (int i = 0; i < bars; i++) {
                BigDecimal value = firstNumber(view.groups().get(i));
                float height = value.abs().multiply(BigDecimal.valueOf(180)).divide(max, 2, java.math.RoundingMode.HALF_UP).floatValue();
                float x = MARGIN + (i * gap);
                stream.addRect(x, base, 20, Math.max(1f, height));
                stream.fill();
                stream.beginText();
                stream.setFont(font, 8);
                stream.newLineAtOffset(x, base - 14);
                stream.showText(printable(value.stripTrailingZeros().toPlainString()));
                stream.endText();
            }
        }
    }

    private static BigDecimal firstNumber(Group group) {
        if (group.values().isEmpty()) {
            return BigDecimal.ZERO;
        }
        try {
            return new BigDecimal(group.values().get(0));
        } catch (NumberFormatException ex) {
            return BigDecimal.ZERO;
        }
    }

    private static void stampPages(PDDocument document, PDFont font) throws IOException {
        int pages = document.getNumberOfPages();
        for (int i = 0; i < pages; i++) {
            String label = (i + 1) + " / " + pages;
            try (PDPageContentStream footer = new PDPageContentStream(
                    document, document.getPage(i), PDPageContentStream.AppendMode.APPEND, true)) {
                footer.beginText();
                footer.setFont(font, 9);
                footer.newLineAtOffset((PDRectangle.A4.getWidth() - textWidth(font, label) * 9f / FONT_SIZE) / 2f, 24);
                footer.showText(label);
                footer.endText();
            }
        }
    }

    private static boolean ascii(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) > 127) {
                return false;
            }
        }
        return true;
    }

    private static String printable(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); ) {
            int point = value.codePointAt(i);
            if (point == '\t' || point == '\n' || point == '\r') {
                out.append(' ');
            } else if (point >= 32) {
                out.appendCodePoint(point);
            }
            i += Character.charCount(point);
        }
        return out.toString();
    }

    private static String visual(String logical) {
        String shaped;
        try {
            shaped = new ArabicShaping(ArabicShaping.LETTERS_SHAPE).shape(logical);
        } catch (ArabicShapingException ex) {
            shaped = logical;
        }
        Bidi bidi = new Bidi(shaped, Bidi.DIRECTION_RIGHT_TO_LEFT);
        return bidi.writeReordered(Bidi.DO_MIRRORING);
    }

    private static float textWidth(PDFont font, String text) throws IOException {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        return font.getStringWidth(text) / 1000f * FONT_SIZE;
    }
}
