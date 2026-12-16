package com.hnp.privatechatbot.service.spreadsheet;

import com.hnp.privatechatbot.dto.ReplyFile;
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
import java.util.List;

/**
 * Renders a verified snapshot. Totals are values, never formulas. The workbook is reopened
 * and its summary total is checked against the calculation before the bytes are returned.
 */
public final class AnalysisWorkbook {

    private AnalysisWorkbook() {
    }

    public static ReplyFile write(String filename, SheetProfile profile, AnalysisPlan plan, SpreadsheetCalculator.Result result,
                                  InputStream source, String extension, int detailLimit) throws IOException {
        try (XSSFWorkbook workbook = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            XSSFCellStyle text = workbook.createCellStyle();
            text.setDataFormat(workbook.createDataFormat().getFormat("@"));
            text.setQuotePrefixed(true);
            int details = writeDetails(workbook, profile, plan, source, extension, detailLimit, text);
            writeSummary(workbook, result, details, detailLimit);
            writeGroups(workbook, plan, profile, result, text);
            workbook.write(out);
            byte[] bytes = out.toByteArray();
            verify(bytes, result);
            String safe = filename == null || filename.isBlank() ? "analysis.xlsx" : filename;
            return new ReplyFile(bytes, safe, "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        }
    }

    private static void writeSummary(XSSFWorkbook workbook, SpreadsheetCalculator.Result result, int details, int detailLimit) {
        XSSFSheet sheet = workbook.createSheet("Summary");
        sheet.setRightToLeft(true);
        String grand = result.groups().isEmpty() || result.groups().get(0).values().isEmpty()
                ? "" : result.groups().get(0).values().get(0);
        row(sheet, 0, "grandTotal", grand, grand);
        row(sheet, 1, "inputRows", Integer.toString(result.inputRows()), "");
        row(sheet, 2, "excludedRows", Integer.toString(result.excludedRows()), "");
        row(sheet, 3, "duplicateRows", Integer.toString(result.duplicateRows()), "");
        row(sheet, 4, "nullMeasures", Integer.toString(result.nullMeasures()), "");
        row(sheet, 5, "eligibleRows", Integer.toString(result.eligibleRows()), "");
        row(sheet, 6, "rowCapReached", Boolean.toString(result.rowCapReached()), "");
        row(sheet, 7, "groupsTruncated", Boolean.toString(result.groupsTruncated()), "");
        row(sheet, 8, "firstSheetRow", Integer.toString(result.firstSheetRow()), "");
        row(sheet, 9, "lastSheetRow", Integer.toString(result.lastSheetRow()), "");
        boolean detailTruncated = result.eligibleRows() > details;
        row(sheet, 10, "detailRows", Integer.toString(details), "");
        row(sheet, 11, "detailTruncated", Boolean.toString(detailTruncated || result.rowCapReached()), "");
        row(sheet, 12, "detailLimit", Integer.toString(detailLimit), "");
        int line = 13;
        for (String definition : result.definitions()) {
            row(sheet, line++, "definition", definition, "");
        }
        sheet.createFreezePane(0, 1);
    }

    private static void writeGroups(XSSFWorkbook workbook, AnalysisPlan plan, SheetProfile profile,
                                    SpreadsheetCalculator.Result result, XSSFCellStyle text) {
        XSSFSheet sheet = workbook.createSheet("Groups");
        sheet.setRightToLeft(true);
        Row header = sheet.createRow(0);
        header.createCell(0, CellType.STRING).setCellValue("group");
        for (int i = 0; i < plan.measures().size(); i++) {
            header.createCell(i + 1, CellType.STRING).setCellValue(label(plan.measures().get(i), profile));
        }
        int r = 1;
        for (SpreadsheetCalculator.GroupLine line : result.groups()) {
            if (line.key().isEmpty()) {
                continue;
            }
            Row row = sheet.createRow(r++);
            writeText(row.createCell(0), line.key(), text);
            for (int c = 0; c < line.values().size(); c++) {
                writeMeasure(row.createCell(c + 1), line.values().get(c), plan.measures().get(c), profile, text);
            }
        }
        if (r > 1) {
            sheet.setAutoFilter(new CellRangeAddress(0, r - 1, 0, plan.measures().size()));
        }
        sheet.createFreezePane(0, 1);
    }

    private static int writeDetails(XSSFWorkbook workbook, SheetProfile profile, AnalysisPlan plan, InputStream source,
                                    String extension, int detailLimit, XSSFCellStyle text) throws IOException {
        XSSFSheet sheet = workbook.createSheet("Details");
        sheet.setRightToLeft(true);
        Row header = sheet.createRow(0);
        header.createCell(0, CellType.STRING).setCellValue("sheetRow");
        for (int i = 0; i < profile.columns().size(); i++) {
            header.createCell(i + 1, CellType.STRING).setCellValue(profile.columns().get(i).header());
        }
        int[] written = new int[1];
        boolean[] headerSeen = new boolean[1];
        if (source != null) {
            SpreadsheetReader.read(source, extension, Integer.MAX_VALUE, row -> {
                if (!sheetMatches(profile.name(), row.sheet())) {
                    return true;
                }
                if (!headerSeen[0]) {
                    headerSeen[0] = true;
                    return true;
                }
                if (written[0] >= detailLimit) {
                    return false;
                }
                if (!eligible(profile, plan, row.cells())) {
                    return true;
                }
                Row out = sheet.createRow(written[0] + 1);
                out.createCell(0, CellType.NUMERIC).setCellValue(row.number());
                for (int i = 0; i < profile.columns().size(); i++) {
                    String value = SheetProfile.SheetText.cell(row.cells(), i);
                    Cell cell = out.createCell(i + 1);
                    SheetProfile.ColumnProfile column = profile.columns().get(i);
                    if (column.kind() == SheetProfile.Kind.DECIMAL) {
                        BigDecimal number = SheetProfile.SheetText.decimal(SheetProfile.SheetText.asciiDigits(value));
                        if (number != null && number.precision() <= 15) {
                            cell.setCellValue(number.doubleValue());
                            continue;
                        }
                    }
                    writeText(cell, value, text);
                }
                written[0]++;
                return true;
            });
        }
        sheet.createFreezePane(0, 1);
        return written[0];
    }

    private static boolean eligible(SheetProfile profile, AnalysisPlan plan, List<String> cells) {
        boolean any = false;
        for (String cell : cells) {
            if (cell != null && !cell.isBlank()) {
                any = true;
                break;
            }
        }
        if (!any) {
            return false;
        }
        for (AnalysisPlan.Filter filter : plan.filters()) {
            SheetProfile.ColumnProfile column = find(profile, filter.columnId());
            String raw = SheetProfile.SheetText.cell(cells, column.index());
            if (!filterMatches(column, filter, raw)) {
                return false;
            }
        }
        return true;
    }

    private static boolean filterMatches(SheetProfile.ColumnProfile column, AnalysisPlan.Filter filter, String raw) {
        if (column.kind() == SheetProfile.Kind.DATE && dateOrdered(filter.op())) {
            int compare = SheetProfile.SheetText.compareIso(raw, filter.value());
            if (compare == Integer.MIN_VALUE) {
                return false;
            }
            return switch (filter.op()) {
                case GT -> compare > 0;
                case GTE -> compare >= 0;
                case LT -> compare < 0;
                case LTE -> compare <= 0;
                case EQ, CONTAINS -> false;
            };
        }
        if (column.kind() == SheetProfile.Kind.DECIMAL && filter.op() != AnalysisPlan.Op.CONTAINS) {
            BigDecimal left = SheetProfile.SheetText.decimal(SheetProfile.SheetText.asciiDigits(raw));
            BigDecimal right = SheetProfile.SheetText.decimal(SheetProfile.SheetText.asciiDigits(filter.value()));
            if (left == null || right == null) {
                return false;
            }
            int compare = left.compareTo(right);
            return switch (filter.op()) {
                case EQ -> compare == 0;
                case GT -> compare > 0;
                case GTE -> compare >= 0;
                case LT -> compare < 0;
                case LTE -> compare <= 0;
                case CONTAINS -> false;
            };
        }
        String left = SheetProfile.SheetText.fold(raw);
        String right = SheetProfile.SheetText.fold(filter.value());
        return switch (filter.op()) {
            case EQ -> left.equals(right);
            case CONTAINS -> left.contains(right);
            case GT, GTE, LT, LTE -> false;
        };
    }

    private static boolean dateOrdered(AnalysisPlan.Op op) {
        return op == AnalysisPlan.Op.GT || op == AnalysisPlan.Op.GTE || op == AnalysisPlan.Op.LT || op == AnalysisPlan.Op.LTE;
    }

    private static void verify(byte[] bytes, SpreadsheetCalculator.Result result) throws IOException {
        if (result.rowCapReached()) {
            throw new IOException("Refusing an incomplete calculation");
        }
        String expected = result.groups().isEmpty() || result.groups().get(0).values().isEmpty()
                ? "" : result.groups().get(0).values().get(0);
        try (XSSFWorkbook workbook = new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
            XSSFSheet summary = workbook.getSheet("Summary");
            String actual = summary.getRow(0).getCell(2).getStringCellValue();
            if (!expected.equals(actual)) {
                throw new IOException("Exported total does not match the verified calculation");
            }
            if (!result.groupsTruncated() && result.groups().size() > 1) {
                BigDecimal sum = BigDecimal.ZERO;
                XSSFSheet groups = workbook.getSheet("Groups");
                for (int r = 1; r <= groups.getLastRowNum(); r++) {
                    Cell cell = groups.getRow(r).getCell(1);
                    if (cell != null && cell.getCellType() == CellType.NUMERIC) {
                        sum = sum.add(BigDecimal.valueOf(cell.getNumericCellValue()));
                    } else if (cell != null && cell.getCellType() == CellType.STRING && !cell.getStringCellValue().isBlank()) {
                        sum = sum.add(new BigDecimal(cell.getStringCellValue()));
                    }
                }
                BigDecimal grand = expected.isBlank() ? BigDecimal.ZERO : new BigDecimal(expected);
                if (sum.compareTo(grand) != 0) {
                    throw new IOException("Grouped export does not reconcile with the grand total");
                }
            }
            for (org.apache.poi.ss.usermodel.Sheet sheet : workbook) {
                for (Row row : sheet) {
                    for (Cell cell : row) {
                        if (cell.getCellType() == CellType.FORMULA) {
                            throw new IOException("Exported workbook contains a formula");
                        }
                    }
                }
            }
        }
    }

    private static String label(AnalysisPlan.Measure measure, SheetProfile profile) {
        if (measure.fn() == AnalysisPlan.Fn.COUNT) {
            return "COUNT";
        }
        return measure.fn() + " " + find(profile, measure.columnId()).header();
    }

    private static void writeMeasure(Cell cell, String value, AnalysisPlan.Measure measure, SheetProfile profile, XSSFCellStyle text) {
        SheetProfile.ColumnProfile column = measure.columnId().isBlank() ? null : find(profile, measure.columnId());
        if (column != null && (column.kind() == SheetProfile.Kind.IDENTIFIER || column.longIdentifier() || column.leadingZero())) {
            writeText(cell, value, text);
            return;
        }
        if (measure.fn() == AnalysisPlan.Fn.COUNT) {
            cell.setCellValue(Integer.parseInt(value));
            return;
        }
        if (value == null || value.isBlank()) {
            cell.setBlank();
            return;
        }
        try {
            BigDecimal number = new BigDecimal(value);
            if (number.precision() > 15 || (column != null && column.kind() == SheetProfile.Kind.IDENTIFIER)) {
                writeText(cell, value, text);
            } else {
                cell.setCellValue(number.doubleValue());
            }
        } catch (NumberFormatException ex) {
            writeText(cell, value, text);
        }
    }

    private static void writeText(Cell cell, String value, XSSFCellStyle text) {
        cell.setCellStyle(text);
        cell.setCellValue(value == null ? "" : value);
    }

    private static void row(XSSFSheet sheet, int index, String name, String value, String check) {
        Row row = sheet.createRow(index);
        row.createCell(0, CellType.STRING).setCellValue(name);
        row.createCell(1, CellType.STRING).setCellValue(value);
        row.createCell(2, CellType.STRING).setCellValue(check);
    }

    private static boolean sheetMatches(String expected, String actual) {
        if (expected == null || expected.isBlank()) {
            return actual == null || actual.isBlank();
        }
        return expected.equals(actual);
    }

    private static SheetProfile.ColumnProfile find(SheetProfile profile, String id) {
        for (SheetProfile.ColumnProfile column : profile.columns()) {
            if (column.id().equals(id)) {
                return column;
            }
        }
        throw new IllegalArgumentException("Unknown column " + id);
    }
}
