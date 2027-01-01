package com.hnp.privatechatbot.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hnp.privatechatbot.dto.ReplyFile;
import com.hnp.privatechatbot.util.PersianPdfSupport;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.openxml4j.opc.PackageRelationship;
import org.apache.poi.openxml4j.opc.TargetMode;
import org.apache.poi.xssf.usermodel.XSSFCellStyle;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.stereotype.Service;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Renders a saved assistant reply into an XLSX workbook or a Persian PDF.
 * Both formats are built in memory from persisted text and validated table blocks.
 * The model is not called, and no template or remote asset is loaded.
 */
@Service
public class ReplyExportService {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** Chooses the renderer. {@code blockIndex} is required only when several tables could match. */
    public ReplyFile render(Long messageId, String format, Integer blockIndex, String visible, String blocksJson) {
        return render(messageId, format, blockIndex, visible, blocksJson, Collections.emptyMap());
    }

    /**
     * Renders an XLSX table or a Persian PDF, optionally embedding server-authorized PNG visuals
     * keyed by block index in place of chart/diagram blocks.
     */
    public ReplyFile render(Long messageId, String format, Integer blockIndex, String visible, String blocksJson,
                            Map<Integer, byte[]> visualImages) {
        String kind = format == null ? "" : format.trim().toLowerCase();
        JsonNode blocks = readBlocks(blocksJson);
        List<JsonNode> tables = tables(blocks);
        Map<Integer, byte[]> safeImages = visualImages == null ? Collections.emptyMap() : visualImages;
        return switch (kind) {
            case "xlsx" -> workbook(messageId, selectTable(blocks, tables, blockIndex));
            case "pdf" -> pdf(messageId, visible, blocks, safeImages);
            default -> throw new IllegalArgumentException("قالب فایل پشتیبانی نمی‌شود");
        };
    }

    /**
     * {@code blockIndex} is the position in the saved block list, the same index the chat page uses.
     * Without an index, a reply that contains one table can still be downloaded.
     */
    private static JsonNode selectTable(JsonNode blocks, List<JsonNode> tables, Integer blockIndex) {
        if (blockIndex != null) {
            if (blocks == null || blockIndex < 0 || blockIndex >= blocks.size()
                    || !"table".equals(blocks.get(blockIndex).path("type").asText())) {
                throw new IllegalArgumentException("جدول انتخاب‌شده در این پاسخ نیست");
            }
            return blocks.get(blockIndex).path("data");
        }
        if (tables.size() == 1) {
            return tables.get(0);
        }
        if (tables.isEmpty()) {
            throw new IllegalArgumentException("جدول معتبری در این پاسخ نیست");
        }
        throw new IllegalArgumentException("برای دریافت اکسل، جدول را انتخاب کنید");
    }

    /**
     * Table blocks in document order. Chart and diagram blocks are skipped here
     * because a workbook has no place for them.
     */
    private static JsonNode readBlocks(String blocksJson) {
        if (blocksJson == null || blocksJson.isBlank()) {
            return null;
        }
        try {
            JsonNode root = JSON.readTree(blocksJson);
            if (!root.isArray()) {
                throw new IllegalArgumentException("ساختار پاسخ قابل خواندن نیست");
            }
            return root;
        } catch (IOException ex) {
            throw new IllegalArgumentException("ساختار پاسخ قابل خواندن نیست");
        }
    }

    private static List<JsonNode> tables(JsonNode root) {
        List<JsonNode> tables = new ArrayList<>();
        if (root == null) {
            return tables;
        }
        for (JsonNode block : root) {
            if ("table".equals(block.path("type").asText())) {
                tables.add(block.path("data"));
            }
        }
        return tables;
    }

    /** One RTL sheet. Identifiers and formula-looking values stay text. The file is reopened before return. */
    private ReplyFile workbook(Long messageId, JsonNode table) {
        JsonNode columns = table.path("columns");
        JsonNode rows = table.path("rows");
        if (!columns.isArray() || columns.isEmpty() || !rows.isArray()) {
            throw new IllegalArgumentException("جدول معتبری در این پاسخ نیست");
        }
        try (XSSFWorkbook workbook = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            XSSFSheet sheet = workbook.createSheet(sheetName(table.path("title").asText("")));
            sheet.setRightToLeft(true);
            XSSFCellStyle text = workbook.createCellStyle();
            text.setDataFormat(workbook.createDataFormat().getFormat("@"));
            text.setQuotePrefixed(true);
            Row header = sheet.createRow(0);
            for (int c = 0; c < columns.size(); c++) {
                Cell cell = header.createCell(c, CellType.STRING);
                cell.setCellValue(columns.get(c).asText(""));
            }
            for (int r = 0; r < rows.size(); r++) {
                Row row = sheet.createRow(r + 1);
                JsonNode source = rows.get(r);
                for (int c = 0; c < columns.size(); c++) {
                    writeCell(row.createCell(c), source.path(c), text);
                }
            }
            sheet.createFreezePane(0, 1);
            if (!rows.isEmpty()) {
                sheet.setAutoFilter(new CellRangeAddress(0, rows.size(), 0, columns.size() - 1));
            }
            for (int c = 0; c < columns.size(); c++) {
                int width = Math.min(40, Math.max(12, columns.get(c).asText("").length() + 2));
                sheet.setColumnWidth(c, width * 256);
            }
            workbook.write(out);
            byte[] bytes = out.toByteArray();
            verifyWorkbook(bytes, rows.size() + 1);
            return new ReplyFile(bytes, "table-" + messageId + ".xlsx",
                    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        } catch (IOException ex) {
            throw new IllegalStateException("Cannot build the workbook", ex);
        }
    }

    /** Numbers stay numeric. Phones, long codes and values that look like formulas are stored as text. */
    private static void writeCell(Cell cell, JsonNode value, XSSFCellStyle text) {
        if (value.isMissingNode() || value.isNull()) {
            cell.setBlank();
            return;
        }
        if (value.isBoolean()) {
            cell.setCellValue(value.booleanValue());
            return;
        }
        if (value.isNumber() && !identifier(value)) {
            cell.setCellValue(value.doubleValue());
            return;
        }
        cell.setCellStyle(text);
        cell.setCellValue(value.asText(""));
    }

    /** A long digit run, a leading zero, or a formula marker must not become a calculated cell. */
    private static boolean identifier(JsonNode value) {
        String text = value.asText("");
        if (text.isEmpty()) {
            return false;
        }
        char first = text.charAt(0);
        if (first == '=' || first == '+' || first == '-' || first == '@') {
            return true;
        }
        String digits = text.replaceAll("[\\s\\-]", "");
        boolean allDigits = !digits.isEmpty() && digits.codePoints().allMatch(ReplyExportService::digit);
        if (allDigits && (digits.length() >= 10 || text.startsWith("0") || text.startsWith("۰"))) {
            return true;
        }
        return value.isNumber() && Math.abs(value.doubleValue()) >= 1.0e10;
    }

    private static boolean digit(int code) {
        return (code >= '0' && code <= '9') || "۰۱۲۳۴۵۶۷۸۹".indexOf(code) >= 0;
    }

    /** Excel sheet names reject a few characters and stop at 31. */
    private static String sheetName(String title) {
        String cleaned = title.replaceAll("[:\\\\/?*\\[\\]]", " ").strip();
        if (cleaned.isEmpty()) {
            cleaned = "Table";
        }
        return cleaned.length() > 31 ? cleaned.substring(0, 31) : cleaned;
    }

    /** Confirms the published bytes are the sheet that was just built. */
    private static void verifyWorkbook(byte[] bytes, int expectedRows) throws IOException {
        try (Workbook opened = WorkbookFactory.create(new ByteArrayInputStream(bytes))) {
            Sheet sheet = opened.getSheetAt(0);
            if (!(opened instanceof XSSFWorkbook xssfBook) || !(sheet instanceof XSSFSheet xssf)
                    || xssf.getCTWorksheet().getSheetViews() == null
                    || !xssf.getCTWorksheet().getSheetViews().getSheetViewArray(0).getRightToLeft()) {
                throw new IllegalStateException("Workbook is not right to left");
            }
            for (PackageRelationship rel : xssfBook.getPackage().getRelationships()) {
                if (rel.getTargetMode() == TargetMode.EXTERNAL) {
                    throw new IllegalStateException("Workbook gained an external link");
                }
            }
            int rows = 0;
            for (Row row : sheet) {
                rows++;
                for (Cell cell : row) {
                    if (cell.getCellType() == CellType.FORMULA) {
                        throw new IllegalStateException("Workbook contains a formula");
                    }
                }
            }
            if (rows != expectedRows) {
                throw new IllegalStateException("Workbook row count changed");
            }
        }
    }

    /**
     * Builds a selectable Persian/bidirectional A4 PDF preserving the exact order of prose,
     * real bordered tables, and embedded chart/diagram visuals (or clean data-table fallbacks).
     */
    private ReplyFile pdf(Long messageId, String visible, JsonNode blocks, Map<Integer, byte[]> visualImages) {
        String content = visible == null ? "" : visible.replace("\r", "");
        boolean defaultRtl = PersianPdfSupport.isRtlParagraph(content, true);
        try (PDDocument document = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PDFont font = PersianPdfSupport.loadFont(document);
            try (PersianPdfSupport.PdfCanvas canvas = new PersianPdfSupport.PdfCanvas(
                    document, font, PersianPdfSupport.MAX_PDF_PAGES, defaultRtl)) {
                if (blocks == null || !blocks.isArray() || blocks.isEmpty()) {
                    canvas.drawMarkdown(content);
                } else {
                    int cursor = 0;
                    for (int i = 0; i < blocks.size(); i++) {
                        JsonNode block = blocks.get(i);
                        int start = Math.max(cursor, Math.min(content.length(), block.path("start").asInt(cursor)));
                        int end = Math.max(start, Math.min(content.length(), block.path("end").asInt(start)));
                        if (start > cursor) {
                            canvas.drawMarkdown(content.substring(cursor, start));
                        }
                        renderPdfBlock(canvas, i, block, visualImages, defaultRtl);
                        cursor = Math.max(cursor, end);
                    }
                    if (cursor < content.length()) {
                        canvas.drawMarkdown(content.substring(cursor));
                    }
                }
                canvas.finishAndStampPages();
            }
            document.save(out);
            byte[] bytes = out.toByteArray();
            if (bytes.length < 5 || bytes[0] != '%' || bytes[1] != 'P' || bytes[2] != 'D' || bytes[3] != 'F') {
                throw new IllegalStateException("PDF signature is missing");
            }
            return new ReplyFile(bytes, "reply-" + messageId + ".pdf", "application/pdf");
        } catch (IllegalArgumentException ex) {
            throw ex;
        } catch (IOException ex) {
            throw new IllegalStateException("Cannot build the PDF", ex);
        }
    }

    /** Renders one rich block at its exact position in the reply. */
    private static void renderPdfBlock(PersianPdfSupport.PdfCanvas canvas, int blockIndex, JsonNode block,
                                       Map<Integer, byte[]> visualImages, boolean defaultRtl) throws IOException {
        String type = block.path("type").asText("");
        JsonNode data = block.path("data");
        switch (type) {
            case "table" -> renderTableBlock(canvas, data, defaultRtl);
            case "chart" -> renderChartBlock(canvas, blockIndex, data, visualImages, defaultRtl);
            case "mermaid" -> renderMermaidBlock(canvas, blockIndex, visualImages);
            default -> {
                // Unknown block types are omitted safely.
            }
        }
    }

    private static void renderTableBlock(PersianPdfSupport.PdfCanvas canvas, JsonNode data, boolean defaultRtl)
            throws IOException {
        List<String> headers = stringList(data.path("columns"));
        if (headers.isEmpty()) {
            return;
        }
        List<List<String>> rows = new ArrayList<>();
        JsonNode rawRows = data.path("rows");
        if (rawRows.isArray()) {
            for (JsonNode row : rawRows) {
                rows.add(stringList(row));
            }
        }
        String title = data.path("title").asText("");
        canvas.drawTable(title.isBlank() ? null : title, headers, rows, defaultRtl);
    }

    private static void renderChartBlock(PersianPdfSupport.PdfCanvas canvas, int blockIndex, JsonNode data,
                                         Map<Integer, byte[]> visualImages, boolean defaultRtl) throws IOException {
        String title = data.path("title").asText("");
        String unit = data.path("unit").asText("");
        String caption = title.isBlank() ? "نمودار" : (unit.isBlank() ? title : title + " (" + unit + ")");

        byte[] rawPng = visualImages.get(blockIndex);
        if (rawPng != null && rawPng.length > 0) {
            try {
                byte[] safePng = PersianPdfSupport.sanitizePng(rawPng);
                canvas.drawImage(safePng, caption);
                return;
            } catch (IllegalArgumentException ignored) {
                // Fall back to the structured data table when an uploaded image fails validation.
            }
        }

        // Without an authorized PNG, print the chart's validated data as a real bordered table.
        String kind = data.path("chartType").asText("");
        if ("gauge".equals(kind)) {
            List<String> headers = List.of("شاخص", unit.isBlank() ? "مقدار" : "مقدار (" + unit + ")");
            List<List<String>> rows = new ArrayList<>();
            rows.add(List.of(data.path("label").asText(title.isBlank() ? "مقدار فعلی" : title),
                    data.path("value").asText("")));
            if (data.has("target") && !data.get("target").isNull()) {
                rows.add(List.of("هدف", data.path("target").asText("")));
            }
            canvas.drawTable(caption, headers, rows, defaultRtl);
            return;
        }

        List<String> categories = stringList(data.path("categories"));
        JsonNode series = data.path("series");
        if (categories.isEmpty() || !series.isArray() || series.isEmpty()) {
            canvas.drawNote("نمودار این پاسخ در فایل PDF رسم نشده است.");
            return;
        }
        List<String> headers = new ArrayList<>();
        headers.add("دسته");
        for (JsonNode s : series) {
            String name = s.path("name").asText("مقدار");
            headers.add(unit.isBlank() ? name : name + " (" + unit + ")");
        }
        List<List<String>> rows = new ArrayList<>(categories.size() + 1);
        for (int r = 0; r < categories.size(); r++) {
            List<String> row = new ArrayList<>(headers.size());
            row.add(categories.get(r));
            for (JsonNode s : series) {
                JsonNode val = s.path("data").path(r);
                row.add(val.isMissingNode() || val.isNull() ? "" : val.asText(""));
            }
            rows.add(row);
        }
        if ("waterfall".equals(kind) && data.has("computedTotal") && !data.get("computedTotal").isNull()) {
            rows.add(List.of("مجموع کل", data.path("computedTotal").asText("")));
        }
        canvas.drawTable(caption, headers, rows, defaultRtl);
    }

    private static void renderMermaidBlock(PersianPdfSupport.PdfCanvas canvas, int blockIndex,
                                           Map<Integer, byte[]> visualImages) throws IOException {
        byte[] rawPng = visualImages.get(blockIndex);
        if (rawPng != null && rawPng.length > 0) {
            try {
                byte[] safePng = PersianPdfSupport.sanitizePng(rawPng);
                canvas.drawImage(safePng, "دیاگرام");
                return;
            } catch (IllegalArgumentException ignored) {
                // Fall back to a concise note when the image is rejected.
            }
        }
        canvas.drawNote("دیاگرام این بخش به‌صورت تصویر در فایل PDF قرار نگرفته است.");
    }

    private static List<String> stringList(JsonNode arrayNode) {
        List<String> items = new ArrayList<>();
        if (arrayNode != null && arrayNode.isArray()) {
            for (JsonNode item : arrayNode) {
                items.add(item == null || item.isNull() ? "" : item.asText(""));
            }
        }
        return items;
    }
}
