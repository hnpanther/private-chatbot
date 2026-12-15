package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.service.tika.PersianTextNormalizer;
import com.hnp.privatechatbot.service.tika.SmartTextChunker;

import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * One streaming pass over an Excel or CSV file. Counts stay exact without keeping every cell,
 * so many concurrent chats do not each hold a copy of the sheet. The model receives this
 * profile, not the raw grid. Knowledge search also indexes the profile plus bounded row batches.
 */
public final class TabularTable {

    /** First line of the factual row statistics. The sheet text follows this block. */
    public static final String MARKER = "آمار جدول";

    private static final int MAX_COLUMNS = 64;
    private static final int DISTINCT_CAP = 24;
    private static final int SAMPLE_ROWS = 3;
    private static final int CELL_CHARS = 80;
    private static final int ENTRY_BYTES = 30 * 1024 * 1024;
    private static final int MAX_SHEETS = 3;

    private TabularTable() {}

    /** CSV, TSV and XLSX are profiled locally and never need the shared Tika worker. */
    public static boolean supports(String extension) {
        if (extension == null) {
            return false;
        }
        return switch (extension.toLowerCase(Locale.ROOT)) {
            case "csv", "tsv", "xlsx" -> true;
            default -> false;
        };
    }

    /**
     * @param maxScanRows how many data rows are counted; the scan stops after this so one huge file cannot stall the queue
     * @param indexRows   how many data rows are kept for search; zero keeps only the profile
     */
    public static TableScan scan(InputStream in, String extension, int maxScanRows, int indexRows) throws IOException {
        int scanCap = Math.max(1, maxScanRows);
        int indexCap = Math.max(0, indexRows);
        return switch (extension == null ? "" : extension.toLowerCase(Locale.ROOT)) {
            case "xlsx" -> scanXlsx(in, scanCap, indexCap);
            case "tsv" -> scanDelimited(in, '\t', scanCap, indexCap);
            default -> scanDelimited(in, (char) 0, scanCap, indexCap);
        };
    }

    /** Row statistics only. The model decides what to do with them. */
    public static String render(TableScan scan, String displayName) {
        if (scan == null || scan.sheets.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        out.append(MARKER).append('\n');
        if (displayName != null && !displayName.isBlank()) {
            out.append("file: ").append(oneLine(displayName, 180)).append('\n');
        }
        for (SheetStats sheet : scan.sheets) {
            if (scan.sheets.size() > 1 && sheet.name != null && !sheet.name.isBlank()) {
                out.append("sheet: ").append(oneLine(sheet.name, 80)).append('\n');
            }
            out.append("تعداد ردیف داده: ").append(sheet.dataRows).append('\n');
            if (sheet.scanCapped) {
                out.append("شمارش در ").append(sheet.dataRows).append(" ردیف متوقف شد.\n");
            }
            out.append("ستون‌ها: ").append(String.join(" | ", sheet.headers)).append('\n');
            for (Column column : sheet.columns) {
                out.append("شمارش «").append(column.name).append("»: ").append(column.describe()).append('\n');
            }
        }
        return out.toString().strip();
    }

    /** Statistics, then the sheet rows. Used as the text a chat attachment shows the model. */
    public static String chatText(TableScan scan, String displayName) {
        String stats = render(scan, displayName);
        if (scan == null) {
            return stats;
        }
        StringBuilder rows = new StringBuilder();
        for (SheetStats sheet : scan.sheets) {
            for (String line : sheet.indexedLines) {
                rows.append(line).append('\n');
            }
        }
        if (rows.isEmpty()) {
            return stats;
        }
        return stats + "\n\n" + rows.toString().strip();
    }

    /**
     * Row batches come first so the worksheet header stays the first indexed chunk.
     * The profile is last and is what answers "how many" without reading every row.
     */
    public static List<SmartTextChunker.TextChunk> knowledgeChunks(TableScan scan, String displayName, int chunkChars) {
        List<SmartTextChunker.TextChunk> chunks = new ArrayList<>();
        int size = Math.max(200, chunkChars);
        if (scan != null) {
            for (SheetStats sheet : scan.sheets) {
                appendRowChunks(chunks, sheet, size);
            }
        }
        String profile = render(scan, displayName);
        if (!profile.isBlank()) {
            chunks.add(new SmartTextChunker.TextChunk(chunks.size(), profile, 1, "خلاصه جدول"));
        }
        List<SmartTextChunker.TextChunk> numbered = new ArrayList<>(chunks.size());
        for (int i = 0; i < chunks.size(); i++) {
            SmartTextChunker.TextChunk chunk = chunks.get(i);
            numbered.add(new SmartTextChunker.TextChunk(i, chunk.text(), chunk.unitNumber(), chunk.unitLabel()));
        }
        return numbered;
    }

    /** Repeat the header on every batch so a retrieved page still shows the column layout. */
    private static void appendRowChunks(List<SmartTextChunker.TextChunk> chunks, SheetStats sheet, int size) {
        List<String> lines = sheet.indexedLines;
        if (lines.isEmpty()) {
            return;
        }
        String header = lines.get(0);
        if (lines.size() == 1) {
            addChunk(chunks, header, sheet, 1, 1);
            return;
        }
        StringBuilder batch = new StringBuilder(header).append('\n');
        int from = 1;
        for (int i = 1; i < lines.size(); i++) {
            String line = lines.get(i);
            if (batch.length() > header.length() + 1 && batch.length() + line.length() + 1 > size) {
                addChunk(chunks, batch.toString().strip(), sheet, from, i - 1);
                batch = new StringBuilder(header).append('\n');
                from = i;
            }
            batch.append(line).append('\n');
        }
        addChunk(chunks, batch.toString().strip(), sheet, from, lines.size() - 1);
    }

    private static void addChunk(List<SmartTextChunker.TextChunk> chunks, String text, SheetStats sheet, int from, int to) {
        String label = "کاربرگ " + sheet.number + " | ردیف " + from + "-" + to;
        chunks.add(new SmartTextChunker.TextChunk(chunks.size(), text, sheet.number, label));
    }

    /** Result of one bounded scan. Indexed lines are only the rows search is allowed to store. */
    public record TableScan(List<SheetStats> sheets) {}

    /** One worksheet or one delimited file. */
    public static final class SheetStats {
        private final int number;
        private final String name;
        private final List<String> headers;
        private final List<Column> columns;
        private final List<String> sample;
        private final List<String> indexedLines;
        private int dataRows;
        private boolean scanCapped;

        private SheetStats(int number, String name, List<String> headers, List<Column> columns,
                           List<String> sample, List<String> indexedLines, int dataRows, boolean scanCapped) {
            this.number = number;
            this.name = name;
            this.headers = headers;
            this.columns = columns;
            this.sample = sample;
            this.indexedLines = indexedLines;
            this.dataRows = dataRows;
            this.scanCapped = scanCapped;
        }
    }

    private static final class Column {
        private final String name;
        private int nonempty;
        private boolean overflow;
        private final LinkedHashMap<String, Integer> values = new LinkedHashMap<>();

        private Column(String name) {
            this.name = name;
        }

        private void accept(String raw) {
            if (raw == null || raw.isBlank()) {
                return;
            }
            nonempty++;
            if (overflow) {
                return;
            }
            String value = oneLine(raw, CELL_CHARS);
            values.merge(value, 1, Integer::sum);
            if (values.size() > DISTINCT_CAP) {
                overflow = true;
                values.clear();
            }
        }

        private String describe() {
            if (nonempty == 0) {
                return "خالی";
            }
            if (overflow) {
                return nonempty + " مقدار پر، بیش از " + DISTINCT_CAP + " مقدار متفاوت";
            }
            return values.entrySet().stream()
                    .sorted((a, b) -> Integer.compare(b.getValue(), a.getValue()))
                    .map(e -> e.getKey() + "=" + e.getValue())
                    .reduce((a, b) -> a + "؛ " + b)
                    .orElse(nonempty + " مقدار پر");
        }
    }

    private static TableScan scanDelimited(InputStream in, char delimiter, int maxScanRows, int indexRows) throws IOException {
        try (var reader = new java.io.BufferedReader(new java.io.InputStreamReader(in, StandardCharsets.UTF_8))) {
            String first = reader.readLine();
            if (first == null) {
                return new TableScan(List.of());
            }
            if (!first.isEmpty() && first.charAt(0) == '\uFEFF') {
                first = first.substring(1);
            }
            if (delimiter == 0) {
                delimiter = chooseDelimiter(first);
            }
            List<String> headerCells = splitCsv(first, delimiter);
            Accumulator acc = new Accumulator(1, "", headerCells, indexRows);
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                if (!acc.add(splitCsv(line, delimiter), maxScanRows)) {
                    break;
                }
            }
            return new TableScan(List.of(acc.finish()));
        }
    }

    private static char chooseDelimiter(String firstLine) {
        int commas = 0;
        int semis = 0;
        int tabs = 0;
        int pipes = 0;
        boolean quote = false;
        for (int i = 0; i < firstLine.length(); i++) {
            char c = firstLine.charAt(i);
            if (c == '"') {
                quote = !quote;
            } else if (!quote) {
                if (c == ',') commas++;
                else if (c == ';') semis++;
                else if (c == '\t') tabs++;
                else if (c == '|') pipes++;
            }
        }
        int best = Math.max(Math.max(commas, semis), Math.max(tabs, pipes));
        if (best == 0) {
            return ',';
        }
        if (best == tabs) return '\t';
        if (best == semis) return ';';
        if (best == pipes) return '|';
        return ',';
    }

    private static List<String> splitCsv(String line, char delimiter) {
        List<String> cells = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean quote = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (quote) {
                if (c == '"') {
                    if (i + 1 < line.length() && line.charAt(i + 1) == '"') {
                        cur.append('"');
                        i++;
                    } else {
                        quote = false;
                    }
                } else {
                    cur.append(c);
                }
            } else if (c == '"') {
                quote = true;
            } else if (c == delimiter) {
                cells.add(cell(cur.toString()));
                cur.setLength(0);
                if (cells.size() >= MAX_COLUMNS) {
                    return cells;
                }
            } else if (c != '\r') {
                cur.append(c);
            }
        }
        if (cells.size() < MAX_COLUMNS) {
            cells.add(cell(cur.toString()));
        }
        return cells;
    }

    private static TableScan scanXlsx(InputStream in, int maxScanRows, int indexRows) throws IOException {
        byte[] shared = null;
        List<byte[]> sheets = new ArrayList<>();
        List<String> names = new ArrayList<>();
        try (ZipInputStream zip = new ZipInputStream(in)) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                String name = entry.getName();
                if ("xl/sharedStrings.xml".equals(name)) {
                    shared = readEntry(zip);
                } else if (name.startsWith("xl/worksheets/sheet") && name.endsWith(".xml") && sheets.size() < MAX_SHEETS) {
                    sheets.add(readEntry(zip));
                    names.add(name);
                }
                zip.closeEntry();
            }
        }
        List<String> strings = shared == null ? List.of() : sharedStrings(shared);
        List<SheetStats> stats = new ArrayList<>();
        for (int i = 0; i < sheets.size(); i++) {
            stats.add(scanSheet(sheets.get(i), strings, i + 1, names.get(i), maxScanRows, indexRows));
        }
        return new TableScan(stats);
    }

    private static byte[] readEntry(InputStream in) throws IOException {
        return in.readNBytes(ENTRY_BYTES + 1);
    }

    private static List<String> sharedStrings(byte[] xml) throws IOException {
        List<String> strings = new ArrayList<>();
        XMLStreamReader reader = xmlReader(xml);
        try {
            StringBuilder text = null;
            boolean inSi = false;
            while (reader.hasNext()) {
                int event = reader.next();
                if (event == XMLStreamConstants.START_ELEMENT && "si".equals(reader.getLocalName())) {
                    inSi = true;
                    text = new StringBuilder();
                } else if (event == XMLStreamConstants.START_ELEMENT && inSi && "t".equals(reader.getLocalName())) {
                    text.append(reader.getElementText());
                } else if (event == XMLStreamConstants.END_ELEMENT && "si".equals(reader.getLocalName())) {
                    strings.add(cell(text == null ? "" : text.toString()));
                    inSi = false;
                }
            }
        } catch (Exception e) {
            throw new IOException("Could not read workbook strings", e);
        }
        return strings;
    }

    private static SheetStats scanSheet(byte[] xml, List<String> strings, int number, String name,
                                        int maxScanRows, int indexRows) throws IOException {
        Accumulator acc = null;
        XMLStreamReader reader = xmlReader(xml);
        try {
            List<String> row = null;
            String type = "";
            int column = -1;
            while (reader.hasNext()) {
                int event = reader.next();
                if (event == XMLStreamConstants.START_ELEMENT) {
                    String local = reader.getLocalName();
                    if ("row".equals(local)) {
                        row = new ArrayList<>();
                    } else if ("c".equals(local) && row != null) {
                        type = attribute(reader, "t");
                        column = columnIndex(attribute(reader, "r"));
                    } else if ("v".equals(local) && row != null) {
                        put(row, column, cellValue(reader.getElementText(), type, strings));
                    } else if ("t".equals(local) && row != null && "inlineStr".equals(type)) {
                        put(row, column, cell(reader.getElementText()));
                    }
                } else if (event == XMLStreamConstants.END_ELEMENT && "row".equals(reader.getLocalName()) && row != null) {
                    if (acc == null) {
                        if (!row.stream().allMatch(String::isBlank)) {
                            acc = new Accumulator(number, name, row, indexRows);
                        }
                    } else if (!acc.add(row, maxScanRows)) {
                        break;
                    }
                    row = null;
                }
            }
        } catch (Exception e) {
            throw new IOException("Could not read worksheet", e);
        }
        return acc == null ? emptySheet(number, name) : acc.finish();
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

    private static String cellValue(String raw, String type, List<String> strings) {
        if ("s".equals(type)) {
            try {
                int index = Integer.parseInt(raw.trim());
                return index >= 0 && index < strings.size() ? strings.get(index) : "";
            } catch (NumberFormatException e) {
                return "";
            }
        }
        return cell(raw);
    }

    private static XMLStreamReader xmlReader(byte[] xml) throws IOException {
        if (xml.length > ENTRY_BYTES) {
            throw new IOException("Spreadsheet entry exceeds the 30MB read limit");
        }
        XMLInputFactory factory = XMLInputFactory.newFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        try {
            return factory.createXMLStreamReader(new ByteArrayInputStream(xml));
        } catch (Exception e) {
            throw new IOException("Could not open spreadsheet XML", e);
        }
    }

    private static final class Accumulator {
        private final int number;
        private final String name;
        private final List<String> headers;
        private final List<Column> columns;
        private final List<String> sample = new ArrayList<>();
        private final List<String> indexed = new ArrayList<>();
        private final int indexRows;
        private int dataRows;
        private boolean scanCapped;

        private Accumulator(int number, String name, List<String> headerCells, int indexRows) {
            this.number = number;
            this.name = name;
            this.indexRows = indexRows;
            this.headers = new ArrayList<>();
            this.columns = new ArrayList<>();
            int width = Math.min(MAX_COLUMNS, Math.max(1, headerCells.size()));
            for (int i = 0; i < width; i++) {
                String header = i < headerCells.size() ? headerCells.get(i) : "";
                if (header.isBlank()) {
                    header = "ستون " + (i + 1);
                }
                headers.add(header);
                columns.add(new Column(header));
            }
            if (indexRows > 0) {
                indexed.add(joinSpace(headers));
            }
        }

        /** @return false when the scan cap is reached and further rows must be ignored */
        private boolean add(List<String> cells, int maxScanRows) {
            if (dataRows >= maxScanRows) {
                scanCapped = true;
                return false;
            }
            boolean any = false;
            for (int i = 0; i < columns.size(); i++) {
                String value = i < cells.size() ? cells.get(i) : "";
                if (!value.isBlank()) {
                    any = true;
                }
                columns.get(i).accept(value);
            }
            if (!any) {
                return true;
            }
            dataRows++;
            List<String> shown = new ArrayList<>(columns.size());
            for (int i = 0; i < columns.size(); i++) {
                shown.add(i < cells.size() ? oneLine(cells.get(i), CELL_CHARS) : "");
            }
            if (sample.size() < SAMPLE_ROWS) {
                sample.add(String.join(" | ", shown));
            }
            if (indexRows > 0 && indexed.size() <= indexRows) {
                indexed.add(joinSpace(shown));
            }
            return true;
        }

        private SheetStats finish() {
            return new SheetStats(number, name, headers, columns, sample, indexed, dataRows, scanCapped);
        }
    }

    private static SheetStats emptySheet(int number, String name) {
        return new SheetStats(number, name, List.of(), List.of(), List.of(), List.of(), 0, false);
    }

    private static String joinSpace(List<String> cells) {
        return String.join(" ", cells).replaceAll(" +", " ").strip();
    }

    private static String cell(String raw) {
        return PersianTextNormalizer.normalize(raw == null ? "" : raw);
    }

    private static String oneLine(String raw, int max) {
        String text = cell(raw).replace('\n', ' ');
        return text.length() <= max ? text : text.substring(0, max);
    }

    private static String attribute(XMLStreamReader reader, String name) {
        String value = reader.getAttributeValue(null, name);
        return value == null ? "" : value;
    }

    private static int columnIndex(String ref) {
        int n = 0;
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
}
