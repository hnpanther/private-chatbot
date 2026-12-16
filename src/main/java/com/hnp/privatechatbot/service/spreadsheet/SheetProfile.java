package com.hnp.privatechatbot.service.spreadsheet;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Column types learned from a bounded sample. The full calculation still reads every later row.
 * Identifiers keep their original text, including leading zeros and Persian digits.
 */
public record SheetProfile(
        String name,
        int sampleRows,
        boolean sampleStopped,
        List<ColumnProfile> columns,
        boolean dateAmbiguous,
        boolean currencyAmbiguous,
        String dateNote,
        String currencyNote) {

    /** How a column may be used in an allowlisted plan. */
    public enum Kind {
        TEXT, DECIMAL, DATE, IDENTIFIER, EMPTY
    }

    /** One column. {@code id} is the server name ({@code c0}); the model never chooses it. */
    public record ColumnProfile(
            String id,
            int index,
            String header,
            Kind kind,
            String unit,
            boolean duplicate,
            boolean leadingZero,
            boolean longIdentifier) {
    }

    /** Samples the first rows of every sheet. */
    public static List<SheetProfile> sample(java.io.InputStream in, String extension, int sampleRows) throws java.io.IOException {
        Map<String, Sampler> sheets = new LinkedHashMap<>();
        SpreadsheetReader.read(in, extension, sampleRows, row -> {
            Sampler sampler = sheets.computeIfAbsent(row.sheet(), name -> new Sampler(name));
            if (sampler.header == null) {
                sampler.header = row.cells();
                return true;
            }
            sampler.observe(row.cells());
            return sampler.rows < sampleRows;
        });
        List<SheetProfile> profiles = new ArrayList<>();
        for (Sampler sampler : sheets.values()) {
            profiles.add(sampler.finish(sampleRows));
        }
        return profiles;
    }

    private static final class Sampler {
        private final String name;
        private List<String> header;
        private final List<ColumnAcc> columns = new ArrayList<>();
        private int rows;
        private boolean stopped;
        private boolean dateAmbiguous;
        private boolean currencyAmbiguous;
        private String dateNote = "";
        private String currencyNote = "";

        private Sampler(String name) {
            this.name = name == null ? "" : name;
        }

        private void observe(List<String> cells) {
            if (rows >= Integer.MAX_VALUE) {
                stopped = true;
                return;
            }
            ensureColumns();
            rows++;
            boolean sawRial = false;
            boolean sawToman = false;
            for (int i = 0; i < columns.size(); i++) {
                String value = i < cells.size() ? cells.get(i) : "";
                columns.get(i).observe(value);
                String folded = SheetText.fold(value);
                if (folded.contains("ریال")) {
                    sawRial = true;
                }
                if (folded.contains("تومان")) {
                    sawToman = true;
                }
                if (columns.get(i).dateStyles > 1) {
                    dateAmbiguous = true;
                    dateNote = "more than one date form";
                }
            }
            if (sawRial && sawToman) {
                currencyAmbiguous = true;
                currencyNote = "ریال و تومان";
            }
        }

        private void ensureColumns() {
            if (!columns.isEmpty() || header == null) {
                return;
            }
            int width = Math.min(SpreadsheetReader.MAX_COLUMNS, Math.max(1, header.size()));
            Map<String, Integer> seen = new LinkedHashMap<>();
            for (int i = 0; i < width; i++) {
                String raw = i < header.size() ? header.get(i) : "";
                String label = raw == null || raw.isBlank() ? "ستون " + (i + 1) : raw;
                String key = SheetText.fold(label);
                seen.merge(key, 1, Integer::sum);
                columns.add(new ColumnAcc(i, label, unitOf(label)));
            }
            for (ColumnAcc column : columns) {
                if (seen.getOrDefault(SheetText.fold(column.header), 0) > 1) {
                    column.duplicate = true;
                }
            }
        }

        private SheetProfile finish(int sampleCap) {
            ensureColumns();
            List<ColumnProfile> done = new ArrayList<>();
            for (ColumnAcc column : columns) {
                done.add(column.finish());
                if (column.dateStyles > 1) {
                    dateAmbiguous = true;
                    dateNote = "more than one date form";
                }
            }
            return new SheetProfile(name, rows, rows >= sampleCap, done, dateAmbiguous, currencyAmbiguous, dateNote, currencyNote);
        }
    }

    private static final class ColumnAcc {
        private final int index;
        private final String header;
        private final String unit;
        private boolean duplicate;
        private int nonempty;
        private int numeric;
        private int dates;
        private int dateStyles;
        private int identifiers;
        private boolean leadingZero;
        private boolean longIdentifier;
        private int lastDateStyle;
        private int calendar;

        private ColumnAcc(int index, String header, String unit) {
            this.index = index;
            this.header = header;
            this.unit = unit;
        }

        private void observe(String raw) {
            if (raw == null || raw.isBlank()) {
                return;
            }
            nonempty++;
            String ascii = SheetText.asciiDigits(raw).trim();
            if (SheetText.longIdentifier(ascii) || SheetText.leadingZero(ascii)) {
                identifiers++;
                leadingZero = leadingZero || SheetText.leadingZero(ascii);
                longIdentifier = longIdentifier || SheetText.longIdentifier(ascii);
                return;
            }
            if (SheetText.decimal(ascii) != null) {
                numeric++;
                return;
            }
            int style = SheetText.dateStyle(raw);
            if (style > 0) {
                dates++;
                if (lastDateStyle != 0 && lastDateStyle != style) {
                    dateStyles = 2;
                }
                lastDateStyle = style;
                if (style == SheetText.AMBIGUOUS_DATE) {
                    dateStyles = 2;
                }
                int year = SheetText.dateYear(raw);
                int kind = year >= 1700 ? 1 : year >= 1200 ? 2 : 0;
                if (kind != 0 && calendar != 0 && calendar != kind) {
                    dateStyles = 2;
                }
                if (kind != 0) {
                    calendar = kind;
                }
            }
        }

        private ColumnProfile finish() {
            Kind kind = Kind.EMPTY;
            if (nonempty > 0) {
                if (identifiers > 0) {
                    kind = Kind.IDENTIFIER;
                } else if (numeric * 5 >= nonempty * 4) {
                    kind = Kind.DECIMAL;
                } else if (dates * 5 >= nonempty * 4) {
                    kind = Kind.DATE;
                } else {
                    kind = Kind.TEXT;
                }
            }
            return new ColumnProfile("c" + index, index, header, kind, unit, duplicate, leadingZero, longIdentifier);
        }
    }

    private static String unitOf(String header) {
        String folded = SheetText.fold(header);
        if (folded.contains("ریال")) {
            return "ریال";
        }
        if (folded.contains("تومان")) {
            return "تومان";
        }
        if (folded.contains("دلار") || folded.contains("usd") || folded.contains("$")) {
            return "USD";
        }
        if (folded.contains("eur") || folded.contains("یورو")) {
            return "EUR";
        }
        return "";
    }

    /** Shared text rules for headers, filters and numbers. */
    public static final class SheetText {
        static final int AMBIGUOUS_DATE = 9;

        private SheetText() {
        }

        public static String fold(String raw) {
            StringBuilder out = new StringBuilder(raw == null ? 0 : raw.length());
            String text = raw == null ? "" : raw;
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                if (c == '\u0643') {
                    c = '\u06A9';
                } else if (c == '\u064A' || c == '\u0649') {
                    c = '\u06CC';
                } else if (c == '\u200C' || c == '\u200D' || c == '\uFEFF') {
                    continue;
                } else if (c >= '\u06F0' && c <= '\u06F9') {
                    c = (char) ('0' + (c - '\u06F0'));
                } else if (c >= '\u0660' && c <= '\u0669') {
                    c = (char) ('0' + (c - '\u0660'));
                } else if (c >= 'A' && c <= 'Z') {
                    c = (char) (c - 'A' + 'a');
                }
                out.append(c);
            }
            return out.toString().replaceAll("\\s+", " ").trim();
        }

        public static String asciiDigits(String raw) {
            StringBuilder out = new StringBuilder(raw.length());
            for (int i = 0; i < raw.length(); i++) {
                char c = raw.charAt(i);
                if (c >= '\u06F0' && c <= '\u06F9') {
                    out.append((char) ('0' + (c - '\u06F0')));
                } else if (c >= '\u0660' && c <= '\u0669') {
                    out.append((char) ('0' + (c - '\u0660')));
                } else {
                    out.append(c);
                }
            }
            return out.toString();
        }

        /** {@code yyyy-mm-dd}, or null when the text is not a year-first date. */
        public static String isoDate(String raw) {
            String text = asciiDigits(raw).trim();
            if (text.matches("\\d{4}-\\d{2}-\\d{2}")) {
                return text;
            }
            if (text.matches("\\d{4}/\\d{2}/\\d{2}")) {
                return text.substring(0, 4) + "-" + text.substring(5, 7) + "-" + text.substring(8, 10);
            }
            return null;
        }

        /**
         * Compares two year-first dates. {@link Integer#MIN_VALUE} means one side is not an ISO date,
         * so the caller must not treat the row as inside the period.
         */
        public static int compareIso(String raw, String expected) {
            String left = isoDate(raw);
            String right = isoDate(expected);
            if (left == null || right == null) {
                return Integer.MIN_VALUE;
            }
            return left.compareTo(right);
        }

        static boolean leadingZero(String ascii) {
            String digits = ascii.replace(" ", "");
            return digits.length() > 1 && digits.charAt(0) == '0' && digits.chars().allMatch(Character::isDigit);
        }

        static boolean longIdentifier(String ascii) {
            String digits = ascii.replace(" ", "");
            return digits.length() > 15 && digits.chars().allMatch(Character::isDigit);
        }

        /** Parses a decimal after stripping currency words and grouping marks. Null when it is not a number. */
        public static BigDecimal decimal(String ascii) {
            if (ascii == null) {
                return null;
            }
            String text = fold(ascii).replace(" ", "").replace(",", "").replace("٬", "")
                    .replace("ریال", "").replace("تومان", "").replace("usd", "").replace("eur", "").replace("$", "");
            if (text.startsWith("+")) {
                text = text.substring(1);
            }
            if (text.isEmpty() || !text.matches("[+-]?\\d+(\\.\\d+)?")) {
                return null;
            }
            try {
                return new BigDecimal(text);
            } catch (NumberFormatException ex) {
                return null;
            }
        }

        /**
         * 1 = ISO or zero-padded year-first, 2 = day-first, 3 = month-first, {@link #AMBIGUOUS_DATE}
         * when both day and month could be the first component.
         */
        static int dateYear(String raw) {
            String text = asciiDigits(raw).trim();
            if (text.length() >= 4 && Character.isDigit(text.charAt(0))) {
                try {
                    return Integer.parseInt(text.substring(0, 4));
                } catch (NumberFormatException ex) {
                    return 0;
                }
            }
            int slash = text.lastIndexOf('/');
            if (slash >= 0 && slash + 5 <= text.length()) {
                try {
                    return Integer.parseInt(text.substring(slash + 1, slash + 5));
                } catch (NumberFormatException ex) {
                    return 0;
                }
            }
            return 0;
        }

        static int dateStyle(String raw) {
            String text = asciiDigits(raw).trim();
            if (text.matches("\\d{4}-\\d{2}-\\d{2}")) {
                return 1;
            }
            if (text.matches("\\d{4}/\\d{2}/\\d{2}")) {
                int year = Integer.parseInt(text.substring(0, 4));
                return year >= 1300 && year <= 1500 ? 1 : 1;
            }
            if (text.matches("\\d{1,2}/\\d{1,2}/\\d{4}")) {
                String[] parts = text.split("/");
                int a = Integer.parseInt(parts[0]);
                int b = Integer.parseInt(parts[1]);
                if (a <= 12 && b <= 12 && a != b) {
                    return AMBIGUOUS_DATE;
                }
                return a > 12 ? 2 : 3;
            }
            return 0;
        }

        public static String cell(List<String> cells, int index) {
            if (index < 0 || index >= cells.size() || cells.get(index) == null) {
                return "";
            }
            return cells.get(index).trim();
        }

        public static String localeKey(String raw) {
            return fold(raw).toLowerCase(Locale.ROOT);
        }
    }
}
