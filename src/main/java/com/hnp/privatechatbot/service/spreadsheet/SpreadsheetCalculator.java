package com.hnp.privatechatbot.service.spreadsheet;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * One streaming pass over every eligible row. Sums use {@link BigDecimal}. Empty numeric cells
 * are skipped by SUM, AVG, MIN and MAX and still counted by COUNT. Duplicate rows are kept and counted.
 */
public final class SpreadsheetCalculator {

    private static final int AVG_SCALE = 4;

    private SpreadsheetCalculator() {
    }

    /** One group key and the formatted measure values, in plan order. */
    public record GroupLine(String key, List<String> values) {
    }

    /** Verified totals for the whole file, plus the groups that fit in the export cap. */
    public record Result(
            int inputRows,
            int excludedRows,
            int duplicateRows,
            int nullMeasures,
            boolean rowCapReached,
            int groupCount,
            boolean groupsTruncated,
            int firstSheetRow,
            int lastSheetRow,
            List<String> definitions,
            List<GroupLine> groups) {

        public int eligibleRows() {
            return inputRows - excludedRows;
        }
    }

    public static Result calculate(InputStream in, String extension, SheetProfile profile, AnalysisPlan plan,
                                   int maxRows, int groupCap) throws IOException {
        Map<String, SheetProfile.ColumnProfile> columns = new HashMap<>();
        for (SheetProfile.ColumnProfile column : profile.columns()) {
            columns.put(column.id(), column);
        }
        List<Integer> groupIndexes = plan.groupColumnIds().stream().map(id -> columns.get(id).index()).toList();
        Acc grand = new Acc();
        Map<String, Acc> groups = new HashMap<>();
        Set<String> seen = new HashSet<>();
        int[] counts = new int[4];
        boolean[] capped = new boolean[2];
        int[] span = new int[]{0, 0};
        boolean[] header = new boolean[1];
        int limit = Math.max(1, groupCap);
        boolean readerCapped = SpreadsheetReader.read(in, extension, maxRows, row -> {
            if (!sameSheet(profile.name(), row.sheet())) {
                return true;
            }
            if (!header[0]) {
                header[0] = true;
                return true;
            }
            if (blank(row.cells())) {
                return true;
            }
            counts[0]++;
            if (span[0] == 0) {
                span[0] = row.number();
            }
            span[1] = row.number();
            if (!seen.add(fingerprint(row.cells()))) {
                counts[2]++;
            }
            if (!passes(profile, plan, row.cells())) {
                counts[1]++;
                return true;
            }
            String key = groupKey(row.cells(), groupIndexes);
            Acc acc = groups.get(key);
            if (acc == null && groups.size() >= limit) {
                capped[1] = true;
                counts[3] += absorb(grand, profile, plan, row.cells());
                return true;
            }
            if (acc == null) {
                acc = new Acc();
                groups.put(key, acc);
            }
            counts[3] += absorb(acc, profile, plan, row.cells());
            absorb(grand, profile, plan, row.cells());
            return true;
        });
        capped[0] = readerCapped;
        List<GroupLine> lines = new ArrayList<>();
        groups.entrySet().stream()
                .sorted(Comparator.<Map.Entry<String, Acc>, BigDecimal>comparing(entry -> sortValue(entry.getValue(), plan)).reversed()
                        .thenComparing(Map.Entry::getKey))
                .forEach(entry -> lines.add(new GroupLine(entry.getKey(), format(entry.getValue(), plan, profile))));
        List<GroupLine> withGrand = new ArrayList<>();
        withGrand.add(new GroupLine("", format(grand, plan, profile)));
        withGrand.addAll(lines);
        return new Result(counts[0], counts[1], counts[2], counts[3], capped[0], groups.size(),
                capped[1], span[0], span[1], definitions(profile, plan), withGrand);
    }

    private static boolean sameSheet(String expected, String actual) {
        if (expected == null || expected.isBlank()) {
            return actual == null || actual.isBlank();
        }
        return expected.equals(actual);
    }

    private static boolean blank(List<String> cells) {
        for (String cell : cells) {
            if (cell != null && !cell.isBlank()) {
                return false;
            }
        }
        return true;
    }

    private static String fingerprint(List<String> cells) {
        return String.join("\u001f", cells);
    }

    private static boolean passes(SheetProfile profile, AnalysisPlan plan, List<String> cells) {
        for (AnalysisPlan.Filter filter : plan.filters()) {
            SheetProfile.ColumnProfile column = column(profile, filter.columnId());
            String raw = SheetProfile.SheetText.cell(cells, column.index());
            if (!matches(column, filter, raw)) {
                return false;
            }
        }
        return true;
    }

    private static boolean matches(SheetProfile.ColumnProfile column, AnalysisPlan.Filter filter, String raw) {
        if (column.kind() == SheetProfile.Kind.DATE && ordered(filter.op())) {
            return dateOrdered(raw, filter);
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

    private static boolean ordered(AnalysisPlan.Op op) {
        return op == AnalysisPlan.Op.GT || op == AnalysisPlan.Op.GTE || op == AnalysisPlan.Op.LT || op == AnalysisPlan.Op.LTE;
    }

    /** A date that is not year-first stays outside the period instead of being guessed. */
    private static boolean dateOrdered(String raw, AnalysisPlan.Filter filter) {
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

    private static String groupKey(List<String> cells, List<Integer> indexes) {
        if (indexes.isEmpty()) {
            return "همه";
        }
        List<String> parts = new ArrayList<>();
        for (int index : indexes) {
            String value = SheetProfile.SheetText.cell(cells, index);
            parts.add(value.isBlank() ? "خالی" : value);
        }
        return String.join(" | ", parts);
    }

    /**
     * Accumulates each distinct numeric column at most once per row so multiple measures on the same column
     * (e.g. SUM + AVG + MIN + MAX) never double-count sums or counts (A23).
     *
     * @return how many distinct numeric measure columns were empty on this row
     */
    private static int absorb(Acc acc, SheetProfile profile, AnalysisPlan plan, List<String> cells) {
        acc.rows++;
        int missing = 0;
        Set<String> seenColumns = new HashSet<>();
        for (AnalysisPlan.Measure measure : plan.measures()) {
            if (measure.fn() == AnalysisPlan.Fn.COUNT || !seenColumns.add(measure.columnId())) {
                continue;
            }
            SheetProfile.ColumnProfile column = column(profile, measure.columnId());
            String raw = SheetProfile.SheetText.cell(cells, column.index());
            BigDecimal number = SheetProfile.SheetText.decimal(SheetProfile.SheetText.asciiDigits(raw));
            if (number == null) {
                missing++;
                continue;
            }
            Bucket bucket = acc.bucket(measure.columnId());
            bucket.sum = bucket.sum.add(number);
            bucket.count++;
            bucket.min = bucket.min == null || number.compareTo(bucket.min) < 0 ? number : bucket.min;
            bucket.max = bucket.max == null || number.compareTo(bucket.max) > 0 ? number : bucket.max;
        }
        return missing;
    }

    private static List<String> format(Acc acc, AnalysisPlan plan, SheetProfile profile) {
        List<String> values = new ArrayList<>();
        for (AnalysisPlan.Measure measure : plan.measures()) {
            if (measure.fn() == AnalysisPlan.Fn.COUNT) {
                values.add(Integer.toString(acc.rows));
                continue;
            }
            Bucket bucket = acc.values.get(measure.columnId());
            values.add(switch (measure.fn()) {
                case COUNT -> Integer.toString(acc.rows);
                case SUM -> bucket == null ? "0" : plain(bucket.sum);
                case AVG -> bucket == null || bucket.count == 0 ? "" : plain(bucket.sum.divide(BigDecimal.valueOf(bucket.count), AVG_SCALE, RoundingMode.HALF_UP));
                case MIN -> bucket == null || bucket.min == null ? "" : plain(bucket.min);
                case MAX -> bucket == null || bucket.max == null ? "" : plain(bucket.max);
            });
        }
        return values;
    }

    private static BigDecimal sortValue(Acc acc, AnalysisPlan plan) {
        if (plan.measures().isEmpty()) {
            return BigDecimal.valueOf(acc.rows);
        }
        AnalysisPlan.Measure first = plan.measures().get(0);
        if (first.fn() == AnalysisPlan.Fn.COUNT) {
            return BigDecimal.valueOf(acc.rows);
        }
        Bucket bucket = acc.values.get(first.columnId());
        if (bucket == null) {
            return BigDecimal.ZERO;
        }
        return switch (first.fn()) {
            case SUM, AVG -> bucket.sum;
            case MIN -> bucket.min == null ? BigDecimal.ZERO : bucket.min;
            case MAX -> bucket.max == null ? BigDecimal.ZERO : bucket.max;
            case COUNT -> BigDecimal.valueOf(acc.rows);
        };
    }

    private static String plain(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString();
    }

    private static SheetProfile.ColumnProfile column(SheetProfile profile, String id) {
        for (SheetProfile.ColumnProfile column : profile.columns()) {
            if (column.id().equals(id)) {
                return column;
            }
        }
        throw new IllegalArgumentException("Unknown column " + id);
    }

    private static List<String> definitions(SheetProfile profile, AnalysisPlan plan) {
        List<String> lines = new ArrayList<>();
        lines.add("SUM, MIN and MAX are exact decimals. AVG is half-up to 4 decimal places.");
        lines.add("Empty numeric cells are skipped by SUM, AVG, MIN and MAX. COUNT still includes those rows.");
        lines.add("Duplicate rows are retained and counted.");
        for (AnalysisPlan.Measure measure : plan.measures()) {
            if (measure.fn() == AnalysisPlan.Fn.COUNT) {
                lines.add("COUNT rows");
                continue;
            }
            SheetProfile.ColumnProfile column = column(profile, measure.columnId());
            String unit = column.unit() == null || column.unit().isBlank() ? "" : " " + column.unit();
            lines.add(measure.fn() + " " + column.header() + " (" + column.id() + ")" + unit);
        }
        for (String id : plan.groupColumnIds()) {
            lines.add("GROUP BY " + column(profile, id).header() + " (" + id + ")");
        }
        for (AnalysisPlan.Filter filter : plan.filters()) {
            lines.add("FILTER " + column(profile, filter.columnId()).header() + " " + filter.op() + " " + filter.value());
        }
        return lines;
    }

    private static final class Acc {
        private int rows;
        private final Map<String, Bucket> values = new HashMap<>();

        private Bucket bucket(String columnId) {
            return values.computeIfAbsent(columnId, id -> new Bucket());
        }
    }

    private static final class Bucket {
        private BigDecimal sum = BigDecimal.ZERO;
        private int count;
        private BigDecimal min;
        private BigDecimal max;
    }
}
