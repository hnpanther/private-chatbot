package com.hnp.privatechatbot.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Renders a saved assistant reply into an XLSX workbook or a Persian PDF.
 * Both formats are built in memory from persisted text and validated table blocks.
 * The model is not called, and no template or remote asset is loaded.
 */
@Service
public class ReplyExportService {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String FONT = "/static/fonts/vazirmatn/Vazirmatn-Regular.ttf";
    private static final int MAX_PDF_PAGES = 40;
    private static final float MARGIN = 48f;
    private static final float FONT_SIZE = 11f;
    private static final float LEADING = 16f;

    /** Chooses the renderer. {@code blockIndex} is required only when several tables could match. */
    public ReplyFile render(Long messageId, String format, Integer blockIndex, String visible, String blocksJson) {
        String kind = format == null ? "" : format.trim().toLowerCase();
        JsonNode blocks = readBlocks(blocksJson);
        List<JsonNode> tables = tables(blocks);
        return switch (kind) {
            case "xlsx" -> workbook(messageId, selectTable(blocks, tables, blockIndex));
            case "pdf" -> pdf(messageId, visible, blocks, tables);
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
     * Selectable RTL text on A4. Table ranges are drawn from their JSON.
     * Chart and diagram source is left out so model markup is not printed.
     */
    private ReplyFile pdf(Long messageId, String visible, JsonNode blocks, List<JsonNode> tables) {
        String narrative = stripRichRanges(visible, blocks);
        boolean skippedGraphic = hasGraphic(blocks);
        try (PDDocument document = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PDFont font = loadFont(document);
            List<String> lines = new ArrayList<>();
            for (String paragraph : narrative.split("\\n")) {
                if (paragraph.isBlank()) {
                    lines.add("");
                    continue;
                }
                lines.addAll(wrap(paragraph, font, width()));
            }
            if (skippedGraphic) {
                lines.add("");
                lines.add("نمودار این پاسخ در فایل PDF رسم نشده است.");
            }
            for (JsonNode table : tables) {
                lines.add("");
                String title = table.path("title").asText("");
                lines.add(title.isBlank() ? "جدول" : "جدول: " + title);
                lines.add(join(table.path("columns")));
                for (JsonNode row : table.path("rows")) {
                    lines.add(join(row));
                }
            }
            int perPage = (int) ((PDRectangle.A4.getHeight() - (MARGIN * 2) - 24) / LEADING);
            int pages = Math.max(1, (lines.size() + perPage - 1) / perPage);
            if (pages > MAX_PDF_PAGES) {
                throw new IllegalArgumentException("این پاسخ برای یک فایل PDF طولانی‌تر از حد مجاز است");
            }
            draw(document, font, lines, perPage, pages);
            document.save(out);
            byte[] bytes = out.toByteArray();
            if (bytes.length < 5 || bytes[0] != '%' || bytes[1] != 'P' || bytes[2] != 'D' || bytes[3] != 'F') {
                throw new IllegalStateException("PDF signature is missing");
            }
            return new ReplyFile(bytes, "reply-" + messageId + ".pdf", "application/pdf");
        } catch (IOException ex) {
            throw new IllegalStateException("Cannot build the PDF", ex);
        }
    }

    private static PDFont loadFont(PDDocument document) throws IOException {
        try (InputStream in = ReplyExportService.class.getResourceAsStream(FONT)) {
            if (in == null) {
                throw new IllegalStateException("Persian font is not bundled");
            }
            return PDType0Font.load(document, in, true);
        }
    }

    private static float width() {
        return PDRectangle.A4.getWidth() - (MARGIN * 2);
    }

    /** Drops chart, diagram and table source. Tables are printed from their validated data instead. */
    private static String stripRichRanges(String visible, JsonNode root) {
        if (visible == null) {
            return "";
        }
        if (root == null) {
            return visible;
        }
        StringBuilder kept = new StringBuilder();
        int cursor = 0;
        for (JsonNode block : root) {
            int start = Math.max(0, Math.min(visible.length(), block.path("start").asInt(0)));
            int end = Math.max(start, Math.min(visible.length(), block.path("end").asInt(start)));
            if (start > cursor) {
                kept.append(visible, cursor, start);
            }
            cursor = Math.max(cursor, end);
        }
        if (cursor < visible.length()) {
            kept.append(visible.substring(cursor));
        }
        return kept.toString().strip();
    }

    private static boolean hasGraphic(JsonNode root) {
        if (root == null) {
            return false;
        }
        for (JsonNode block : root) {
            String type = block.path("type").asText();
            if ("chart".equals(type) || "mermaid".equals(type)) {
                return true;
            }
        }
        return false;
    }

    private static String join(JsonNode cells) {
        if (!cells.isArray()) {
            return "";
        }
        StringBuilder line = new StringBuilder();
        for (int i = 0; i < cells.size(); i++) {
            if (i > 0) {
                line.append(" | ");
            }
            line.append(cells.get(i).isNull() ? "" : cells.get(i).asText(""));
        }
        return line.toString();
    }

    /** Breaks a logical paragraph into lines that fit the page after Persian shaping. */
    private List<String> wrap(String paragraph, PDFont font, float maxWidth) throws IOException {
        List<String> lines = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (String word : paragraph.split(" ")) {
            String candidate = current.isEmpty() ? word : current + " " + word;
            if (textWidth(font, visual(candidate)) <= maxWidth) {
                current.setLength(0);
                current.append(candidate);
                continue;
            }
            if (!current.isEmpty()) {
                lines.add(current.toString());
                current.setLength(0);
            }
            if (textWidth(font, visual(word)) <= maxWidth) {
                current.append(word);
            } else {
                lines.addAll(splitLong(word, font, maxWidth));
            }
        }
        if (!current.isEmpty()) {
            lines.add(current.toString());
        }
        return lines;
    }

    private List<String> splitLong(String word, PDFont font, float maxWidth) throws IOException {
        List<String> parts = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (int i = 0; i < word.length(); ) {
            int point = word.codePointAt(i);
            String next = current.toString() + new String(Character.toChars(point));
            if (textWidth(font, visual(next)) > maxWidth && !current.isEmpty()) {
                parts.add(current.toString());
                current.setLength(0);
            } else {
                current.appendCodePoint(point);
                i += Character.charCount(point);
            }
        }
        if (!current.isEmpty()) {
            parts.add(current.toString());
        }
        return parts;
    }

    private static float textWidth(PDFont font, String text) throws IOException {
        if (text.isEmpty()) {
            return 0;
        }
        return font.getStringWidth(text) / 1000f * FONT_SIZE;
    }

    /** Shapes Arabic letters and reorders the line for a left-to-right PDF canvas. */
    private static String visual(String logical) {
        if (logical == null || logical.isEmpty()) {
            return "";
        }
        String shaped;
        try {
            shaped = new ArabicShaping(ArabicShaping.LETTERS_SHAPE).shape(logical);
        } catch (ArabicShapingException ex) {
            shaped = logical;
        }
        Bidi bidi = new Bidi(shaped, Bidi.DIRECTION_RIGHT_TO_LEFT);
        return bidi.writeReordered(Bidi.DO_MIRRORING);
    }

    private void draw(PDDocument document, PDFont font, List<String> lines, int perPage, int pages) throws IOException {
        List<PDPage> pageList = new ArrayList<>();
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
                    pageList.add(page);
                    stream = new PDPageContentStream(document, page);
                    y = PDRectangle.A4.getHeight() - MARGIN;
                    onPage = 0;
                }
                if (!line.isBlank()) {
                    String shown = visual(line);
                    float x = PDRectangle.A4.getWidth() - MARGIN - textWidth(font, shown);
                    stream.beginText();
                    stream.setFont(font, FONT_SIZE);
                    stream.newLineAtOffset(Math.max(MARGIN, x), y);
                    stream.showText(shown);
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
        if (pageList.isEmpty()) {
            document.addPage(new PDPage(PDRectangle.A4));
            pageList.add(document.getPage(0));
        }
        for (int i = 0; i < pageList.size(); i++) {
            String label = (i + 1) + " / " + pages;
            String shown = visual(label);
            try (PDPageContentStream footer = new PDPageContentStream(
                    document, pageList.get(i), PDPageContentStream.AppendMode.APPEND, true)) {
                footer.beginText();
                footer.setFont(font, 9);
                footer.newLineAtOffset((PDRectangle.A4.getWidth() - textWidth(font, shown) * 9f / FONT_SIZE) / 2f, 24);
                footer.showText(shown);
                footer.endText();
            }
        }
    }
}
