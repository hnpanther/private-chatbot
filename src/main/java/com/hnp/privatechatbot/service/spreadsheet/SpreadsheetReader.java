package com.hnp.privatechatbot.service.spreadsheet;

import org.apache.poi.openxml4j.opc.OPCPackage;
import org.apache.poi.xssf.eventusermodel.XSSFReader;
import org.apache.poi.xssf.model.SharedStrings;

import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamReader;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Streams CSV, TSV and XLSX rows without keeping the grid. One visitor call is one physical
 * sheet row, including the header. Returning false stops that sheet and continues with the next.
 */
public final class SpreadsheetReader {

    static final int MAX_COLUMNS = 64;
    private static final int MAX_SHEETS = 8;

    private SpreadsheetReader() {
    }

    /** One physical row. {@code number} is the sheet row number, starting at 1 for the first line. */
    public record Row(String sheet, int number, List<String> cells) {
    }

    /** @return false to stop reading the current sheet */
    @FunctionalInterface
    public interface Visitor {
        boolean onRow(Row row) throws IOException;
    }

    /**
     * Reads every sheet until {@code maxRows} data rows have been offered on that sheet.
     * The header counts as a row but not toward the cap. A sheet that hits the cap is marked
     * by one extra call with an empty cell list and {@code number == -1}; the visitor should ignore it.
     */
    public static boolean read(InputStream in, String extension, int maxRows, Visitor visitor) throws IOException {
        int cap = Math.max(1, maxRows);
        String kind = extension == null ? "" : extension.toLowerCase(Locale.ROOT);
        if ("xlsx".equals(kind)) {
            return readXlsx(in, cap, visitor);
        }
        char delimiter = "tsv".equals(kind) ? '\t' : 0;
        return readDelimited(in, delimiter, cap, visitor);
    }

    private static boolean readDelimited(InputStream in, char delimiter, int maxRows, Visitor visitor) throws IOException {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            StringBuilder field = new StringBuilder();
            List<String> cells = new ArrayList<>();
            boolean quote = false;
            boolean capped = false;
            int line = 1;
            int dataRows = 0;
            boolean headerSeen = false;
            int value = reader.read();
            if (value == '\uFEFF') {
                value = reader.read();
            }
            while (value >= 0) {
                char c = (char) value;
                if (quote) {
                    if (c == '"') {
                        int next = reader.read();
                        if (next == '"') {
                            field.append('"');
                        } else {
                            quote = false;
                            value = next;
                            continue;
                        }
                    } else {
                        field.append(c);
                    }
                } else if (c == '"') {
                    quote = true;
                } else if (delimiter == 0 && (c == ',' || c == ';' || c == '\t' || c == '|')) {
                    delimiter = c;
                    push(cells, field);
                } else if (delimiter != 0 && c == delimiter) {
                    push(cells, field);
                } else if (c == '\n' || c == '\r') {
                    if (c == '\r') {
                        reader.mark(1);
                        int next = reader.read();
                        if (next != '\n' && next >= 0) {
                            reader.reset();
                        }
                    }
                    push(cells, field);
                    if (!blank(cells)) {
                        if (!headerSeen) {
                            headerSeen = true;
                            if (!visitor.onRow(new Row("", line, List.copyOf(cells)))) {
                                return capped;
                            }
                        } else if (dataRows >= maxRows) {
                            capped = true;
                            break;
                        } else {
                            dataRows++;
                            if (!visitor.onRow(new Row("", line, List.copyOf(cells)))) {
                                return capped;
                            }
                        }
                    }
                    cells.clear();
                    line++;
                } else {
                    field.append(c);
                }
                value = reader.read();
            }
            if (field.length() > 0 || !cells.isEmpty()) {
                push(cells, field);
                if (!blank(cells)) {
                    if (!headerSeen) {
                        visitor.onRow(new Row("", line, List.copyOf(cells)));
                    } else if (dataRows < maxRows) {
                        visitor.onRow(new Row("", line, List.copyOf(cells)));
                    } else {
                        capped = true;
                    }
                }
            }
            return capped;
        }
    }

    private static void push(List<String> cells, StringBuilder field) {
        if (cells.size() < MAX_COLUMNS) {
            cells.add(clean(field.toString()));
        }
        field.setLength(0);
    }

    private static boolean readXlsx(InputStream in, int maxRows, Visitor visitor) throws IOException {
        boolean capped = false;
        try (OPCPackage pkg = OPCPackage.open(in)) {
            XSSFReader reader = new XSSFReader(pkg);
            SharedStrings strings = reader.getSharedStringsTable();
            XSSFReader.SheetIterator sheets = (XSSFReader.SheetIterator) reader.getSheetsData();
            int seen = 0;
            while (sheets.hasNext() && seen < MAX_SHEETS) {
                try (InputStream sheet = sheets.next()) {
                    if (readSheet(sheet, strings, sheets.getSheetName(), maxRows, visitor)) {
                        capped = true;
                    }
                }
                seen++;
            }
        } catch (IOException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IOException("Could not read the workbook", ex);
        }
        return capped;
    }

    private static boolean readSheet(InputStream in, SharedStrings strings, String sheet, int maxRows, Visitor visitor)
            throws Exception {
        XMLInputFactory factory = XMLInputFactory.newFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        XMLStreamReader xml = factory.createXMLStreamReader(in);
        List<String> row = null;
        String type = "";
        int column = -1;
        int rowNumber = 0;
        boolean headerSeen = false;
        int dataRows = 0;
        boolean capped = false;
        while (xml.hasNext()) {
            int event = xml.next();
            if (event == XMLStreamConstants.START_ELEMENT) {
                String local = xml.getLocalName();
                if ("row".equals(local)) {
                    row = new ArrayList<>();
                    rowNumber = rowNumber(xml.getAttributeValue(null, "r"), rowNumber);
                } else if ("c".equals(local) && row != null) {
                    type = attribute(xml, "t");
                    column = columnIndex(attribute(xml, "r"));
                } else if ("v".equals(local) && row != null) {
                    put(row, column, cellValue(xml.getElementText(), type, strings));
                } else if ("t".equals(local) && row != null && "inlineStr".equals(type)) {
                    put(row, column, clean(xml.getElementText()));
                }
            } else if (event == XMLStreamConstants.END_ELEMENT && "row".equals(xml.getLocalName()) && row != null) {
                if (!blank(row)) {
                    if (!headerSeen) {
                        headerSeen = true;
                        if (!visitor.onRow(new Row(sheet, rowNumber, List.copyOf(row)))) {
                            return capped;
                        }
                    } else if (dataRows >= maxRows) {
                        capped = true;
                        return true;
                    } else {
                        dataRows++;
                        if (!visitor.onRow(new Row(sheet, rowNumber, List.copyOf(row)))) {
                            return capped;
                        }
                    }
                }
                row = null;
            }
        }
        return capped;
    }

    private static int rowNumber(String ref, int previous) {
        if (ref == null || ref.isBlank()) {
            return previous + 1;
        }
        try {
            return Integer.parseInt(ref.trim());
        } catch (NumberFormatException ex) {
            return previous + 1;
        }
    }

    private static String cellValue(String raw, String type, SharedStrings strings) {
        if ("s".equals(type) && strings != null) {
            try {
                int index = Integer.parseInt(raw.trim());
                if (index >= 0 && index < strings.getCount()) {
                    return clean(strings.getItemAt(index).getString());
                }
            } catch (NumberFormatException ex) {
                return "";
            }
            return "";
        }
        return clean(raw);
    }

    private static void put(List<String> row, int column, String value) {
        if (column < 0 || column >= MAX_COLUMNS) {
            return;
        }
        while (row.size() <= column) {
            row.add("");
        }
        row.set(column, value);
    }

    private static int columnIndex(String ref) {
        int n = 0;
        if (ref == null) {
            return 0;
        }
        for (int i = 0; i < ref.length(); i++) {
            char c = ref.charAt(i);
            if (c >= 'A' && c <= 'Z') {
                n = n * 26 + (c - 'A' + 1);
            } else if (c >= 'a' && c <= 'z') {
                n = n * 26 + (c - 'a' + 1);
            } else {
                break;
            }
        }
        return n == 0 ? 0 : n - 1;
    }

    private static String attribute(XMLStreamReader reader, String name) {
        String value = reader.getAttributeValue(null, name);
        return value == null ? "" : value;
    }

    private static boolean blank(List<String> cells) {
        for (String cell : cells) {
            if (cell != null && !cell.isBlank()) {
                return false;
            }
        }
        return true;
    }

    private static String clean(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '\u0643') {
                out.append('\u06A9');
            } else if (c == '\u064A' || c == '\u0649') {
                out.append('\u06CC');
            } else if (c != '\uFEFF' && c != '\r') {
                out.append(c);
            }
        }
        return out.toString().trim();
    }
}
