package com.hnp.privatechatbot.service.spreadsheet;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Turns a question into an allowlisted plan. Column ids are resolved here.
 * The plan has no SQL, script, path or connection string.
 */
public final class AnalysisPlanner {

    private static final Pattern INTENT = Pattern.compile(
            "تعداد|چند\\s*نفر|چند\\s*تا|چند\\s*ردیف|چند\\s*رکورد|how many|\\bcount\\b|جمع|مجموع|\\bsum\\b|میانگین|\\baverage\\b|\\bavg\\b|کمترین|کمینه|حداقل|\\bmin\\b|بیشترین|بیشینه|حداکثر|\\bmax\\b");
    private static final Pattern EXPORT = Pattern.compile("خروجی|دانلود|\\bexport\\b");
    private static final Pattern EXPORT_FILE = Pattern.compile("اکسل|xlsx|excel|کامل");
    private static final Pattern GROUP = Pattern.compile("بر اساس|به تفکیک|group by");
    private static final Pattern COLUMN_NO = Pattern.compile("ستون\\s*(\\d+)|\\bc(\\d+)\\b");
    private static final Pattern PERIOD = Pattern.compile(
            "(?:از|from)\\s+(\\d{4}-\\d{2}-\\d{2}|\\d{4}/\\d{2}/\\d{2})\\s+(?:تا|to)\\s+(\\d{4}-\\d{2}-\\d{2}|\\d{4}/\\d{2}/\\d{2})");

    private AnalysisPlanner() {
    }

    /** A plan, a clarification, or a skip when the question is not a calculation. */
    public record Decision(AnalysisPlan plan, String clarification, boolean exportOnly) {
        public static Decision skip() {
            return new Decision(null, null, false);
        }

        public boolean applicable() {
            return plan != null || clarification != null || exportOnly;
        }
    }

    public static Decision decide(List<SheetProfile> sheets, String question) {
        String folded = SheetProfile.SheetText.fold(question);
        boolean export = EXPORT.matcher(folded).find() && EXPORT_FILE.matcher(folded).find();
        if (!INTENT.matcher(folded).find()) {
            return export ? new Decision(null, null, true) : Decision.skip();
        }
        List<SheetProfile> usable = sheets.stream().filter(sheet -> !sheet.columns().isEmpty()).toList();
        if (usable.isEmpty()) {
            return new Decision(null, "ستونی در این فایل پیدا نشد.", false);
        }
        SheetProfile sheet = chooseSheet(usable, folded);
        if (sheet == null) {
            return new Decision(null, "چند کاربرگ داده دارد. نام کاربرگ را بگویید: " + names(usable), false);
        }
        if (sheet.currencyAmbiguous()) {
            return new Decision(null, "واحد پول در این کاربرگ یکدست نیست (" + sheet.currencyNote() + "). واحد را مشخص کنید.", false);
        }
        ColumnRef group = groupColumn(sheet, folded);
        if (group.error != null) {
            return new Decision(null, group.error, false);
        }
        List<AnalysisPlan.Measure> measures = measures(sheet, folded, group.column);
        if (measures == null) {
            return new Decision(null, measureClarification(sheet, folded), false);
        }
        List<AnalysisPlan.Filter> filters = new ArrayList<>();
        String filterError = filters(sheet, folded, filters);
        if (filterError != null) {
            return new Decision(null, filterError, false);
        }
        String periodError = applyPeriod(sheet, folded, filters);
        if (periodError != null) {
            return new Decision(null, periodError, false);
        }
        if (sheet.dateAmbiguous() && filters.stream().anyMatch(filter -> kind(sheet, filter.columnId()) == SheetProfile.Kind.DATE)) {
            return new Decision(null, "نظام تاریخ این ستون مبهم است. تاریخ را با سال-ماه-روز بنویسید.", false);
        }
        return new Decision(new AnalysisPlan(sheet.name(), group.column == null ? List.of() : List.of(group.column.id()),
                measures, filters), null, false);
    }

    /** Inclusive year-first bounds, or null when the question does not name a period. */
    public static String[] periodBounds(String folded) {
        if (folded == null || folded.isBlank()) {
            return null;
        }
        Matcher matcher = PERIOD.matcher(folded);
        if (!matcher.find()) {
            return null;
        }
        return new String[]{matcher.group(1).replace('/', '-'), matcher.group(2).replace('/', '-')};
    }

    private static String applyPeriod(SheetProfile sheet, String folded, List<AnalysisPlan.Filter> filters) {
        String[] bounds = periodBounds(folded);
        if (bounds == null) {
            return null;
        }
        if (bounds[0].compareTo(bounds[1]) > 0) {
            return "بازه نامعتبر است.";
        }
        if (sheet.dateAmbiguous()) {
            return "نظام تاریخ این ستون مبهم است. تاریخ را با سال-ماه-روز بنویسید.";
        }
        List<SheetProfile.ColumnProfile> dates = new ArrayList<>();
        for (SheetProfile.ColumnProfile column : sheet.columns()) {
            if (column.kind() == SheetProfile.Kind.DATE) {
                dates.add(column);
            }
        }
        if (dates.isEmpty()) {
            return "ستونی از نوع تاریخ برای این بازه پیدا نشد.";
        }
        SheetProfile.ColumnProfile chosen = null;
        if (dates.size() == 1) {
            chosen = dates.get(0);
        } else {
            for (SheetProfile.ColumnProfile column : dates) {
                String header = SheetProfile.SheetText.fold(column.header());
                if (header.length() >= 2 && folded.contains(header)) {
                    if (chosen != null) {
                        return "کدام ستون تاریخ برای این بازه است؟ " + dateNames(dates);
                    }
                    chosen = column;
                }
            }
            if (chosen == null) {
                return "کدام ستون تاریخ برای این بازه است؟ " + dateNames(dates);
            }
        }
        filters.add(new AnalysisPlan.Filter(chosen.id(), AnalysisPlan.Op.GTE, bounds[0]));
        filters.add(new AnalysisPlan.Filter(chosen.id(), AnalysisPlan.Op.LTE, bounds[1]));
        return null;
    }

    private static String dateNames(List<SheetProfile.ColumnProfile> dates) {
        List<String> names = new ArrayList<>();
        for (SheetProfile.ColumnProfile column : dates) {
            names.add(column.header());
        }
        return String.join("، ", names);
    }

    private static SheetProfile chooseSheet(List<SheetProfile> sheets, String folded) {
        if (sheets.size() == 1) {
            return sheets.get(0);
        }
        SheetProfile found = null;
        for (SheetProfile sheet : sheets) {
            String name = SheetProfile.SheetText.fold(sheet.name());
            if (!name.isBlank() && folded.contains(name)) {
                if (found != null) {
                    return null;
                }
                found = sheet;
            }
        }
        return found;
    }

    private static String names(List<SheetProfile> sheets) {
        List<String> names = new ArrayList<>();
        for (SheetProfile sheet : sheets) {
            names.add(sheet.name() == null || sheet.name().isBlank() ? "بدون نام" : sheet.name());
        }
        return String.join("، ", names);
    }

    private static ColumnRef groupColumn(SheetProfile sheet, String folded) {
        Matcher matcher = GROUP.matcher(folded);
        if (!matcher.find()) {
            return ColumnRef.none();
        }
        String clause = folded.substring(matcher.end());
        int stop = indexOfAny(clause, "برابر", "مساوی", "بزرگتر", "کوچکتر", "بیشتر از", "کمتر از", "شامل", " از ", " from ");
        if (stop >= 0) {
            clause = clause.substring(0, stop);
        }
        return oneColumn(sheet, clause, "ستونی برای گروه‌بندی پیدا نشد.");
    }

    private static List<AnalysisPlan.Measure> measures(SheetProfile sheet, String folded, SheetProfile.ColumnProfile group) {
        List<AnalysisPlan.Measure> measures = new ArrayList<>();
        if (folded.contains("تعداد") || folded.contains("چند") || folded.contains("how many") || folded.contains("count")) {
            measures.add(new AnalysisPlan.Measure(AnalysisPlan.Fn.COUNT, ""));
        }
        AnalysisPlan.Fn numeric = numericFn(folded);
        if (numeric == null) {
            return measures.isEmpty() ? null : measures;
        }
        SheetProfile.ColumnProfile column = measureColumn(sheet, folded, group);
        if (column == null) {
            return null;
        }
        if (column.kind() == SheetProfile.Kind.IDENTIFIER) {
            return null;
        }
        if (column.kind() != SheetProfile.Kind.DECIMAL && numeric != AnalysisPlan.Fn.COUNT) {
            return null;
        }
        measures.add(new AnalysisPlan.Measure(numeric, column.id()));
        return measures;
    }

    private static String measureClarification(SheetProfile sheet, String folded) {
        SheetProfile.ColumnProfile named = mentioned(sheet, folded, null).column;
        if (named != null && named.kind() == SheetProfile.Kind.IDENTIFIER) {
            return "ستون «" + named.header() + "» شناسه است و به‌عنوان عدد جمع نمی‌شود. صفرهای اول و رقم‌های طولانی حفظ شده‌اند.";
        }
        List<String> numeric = new ArrayList<>();
        for (SheetProfile.ColumnProfile column : sheet.columns()) {
            if (column.kind() == SheetProfile.Kind.DECIMAL) {
                numeric.add(column.header() + " (ستون " + (column.index() + 1) + ")");
            }
        }
        if (numeric.isEmpty()) {
            return "ستون عددی برای این محاسبه پیدا نشد.";
        }
        return "کدام ستون محاسبه شود؟ " + String.join("، ", numeric);
    }

    private static SheetProfile.ColumnProfile measureColumn(SheetProfile sheet, String folded, SheetProfile.ColumnProfile group) {
        ColumnRef named = mentioned(sheet, folded, group);
        if (named.error != null) {
            return null;
        }
        if (named.column != null && named.column.kind() == SheetProfile.Kind.DECIMAL) {
            return named.column;
        }
        if (named.column != null && named.column.kind() == SheetProfile.Kind.IDENTIFIER) {
            return named.column;
        }
        List<SheetProfile.ColumnProfile> decimals = sheet.columns().stream()
                .filter(column -> column.kind() == SheetProfile.Kind.DECIMAL)
                .filter(column -> group == null || !column.id().equals(group.id()))
                .toList();
        if (decimals.size() == 1) {
            return decimals.get(0);
        }
        return null;
    }

    private static AnalysisPlan.Fn numericFn(String folded) {
        if (folded.contains("میانگین") || folded.contains("average") || folded.contains("avg")) {
            return AnalysisPlan.Fn.AVG;
        }
        if (folded.contains("کمترین") || folded.contains("کمینه") || folded.contains("حداقل") || containsWord(folded, "min")) {
            return AnalysisPlan.Fn.MIN;
        }
        if (folded.contains("بیشترین") || folded.contains("بیشینه") || folded.contains("حداکثر") || containsWord(folded, "max")) {
            return AnalysisPlan.Fn.MAX;
        }
        if (folded.contains("جمع") || folded.contains("مجموع") || containsWord(folded, "sum")) {
            return AnalysisPlan.Fn.SUM;
        }
        return null;
    }

    private static String filters(SheetProfile sheet, String folded, List<AnalysisPlan.Filter> filters) {
        String[][] ops = {
                {"بزرگتر از", "GT"}, {"بیشتر از", "GT"}, {"کوچکتر از", "LT"}, {"کمتر از", "LT"},
                {"برابر با", "EQ"}, {"برابر", "EQ"}, {"مساوی", "EQ"}, {"شامل", "CONTAINS"}, {"=", "EQ"}
        };
        for (String[] op : ops) {
            int at = folded.indexOf(op[0]);
            if (at < 0) {
                continue;
            }
            String before = folded.substring(0, at);
            String after = folded.substring(at + op[0].length()).trim();
            ColumnRef column = oneColumn(sheet, before, null);
            if (column.column == null) {
                return "ستون شرط پیدا نشد.";
            }
            if (column.error != null) {
                return column.error;
            }
            String value = firstValue(after);
            if (value.isBlank()) {
                return "مقدار شرط را بنویسید.";
            }
            AnalysisPlan.Op parsed = AnalysisPlan.Op.valueOf(op[1]);
            if ((parsed == AnalysisPlan.Op.GT || parsed == AnalysisPlan.Op.LT)
                    && column.column.kind() != SheetProfile.Kind.DECIMAL) {
                return "مقایسهٔ عددی فقط روی ستون عددی ممکن است.";
            }
            filters.add(new AnalysisPlan.Filter(column.column.id(), parsed, value));
            return null;
        }
        return null;
    }

    private static String firstValue(String after) {
        String stop = after;
        int cut = indexOfAny(stop, " بر اساس", " به تفکیک", " group by");
        if (cut >= 0) {
            stop = stop.substring(0, cut);
        }
        return stop.replaceAll("^[\"'«]+|[\"'»]+$", "").trim();
    }

    private static ColumnRef mentioned(SheetProfile sheet, String folded, SheetProfile.ColumnProfile except) {
        return oneColumn(sheet, folded, null, except);
    }

    private static ColumnRef oneColumn(SheetProfile sheet, String folded, String missing) {
        return oneColumn(sheet, folded, missing, null);
    }

    private static ColumnRef oneColumn(SheetProfile sheet, String folded, String missing, SheetProfile.ColumnProfile except) {
        Matcher number = COLUMN_NO.matcher(folded);
        if (number.find()) {
            int index = Integer.parseInt(number.group(1) != null ? number.group(1) : number.group(2));
            if (number.group(1) != null) {
                index = index - 1;
            }
            for (SheetProfile.ColumnProfile column : sheet.columns()) {
                if (column.index() == index) {
                    return ColumnRef.of(column);
                }
            }
        }
        SheetProfile.ColumnProfile best = null;
        int duplicates = 0;
        for (SheetProfile.ColumnProfile column : sheet.columns()) {
            if (except != null && column.id().equals(except.id())) {
                continue;
            }
            String header = SheetProfile.SheetText.fold(column.header());
            if (header.length() < 2 || !folded.contains(header)) {
                continue;
            }
            if (best == null || header.length() > SheetProfile.SheetText.fold(best.header()).length()) {
                best = column;
                duplicates = column.duplicate() ? 2 : 1;
            } else if (column.duplicate() && header.equals(SheetProfile.SheetText.fold(best.header()))) {
                duplicates++;
            }
        }
        if (best == null) {
            return missing == null ? ColumnRef.none() : new ColumnRef(null, missing);
        }
        if (best.duplicate() || duplicates > 1) {
            return new ColumnRef(null, duplicateMessage(sheet, best.header()));
        }
        return ColumnRef.of(best);
    }

    private static String duplicateMessage(SheetProfile sheet, String header) {
        List<String> places = new ArrayList<>();
        String key = SheetProfile.SheetText.fold(header);
        for (SheetProfile.ColumnProfile column : sheet.columns()) {
            if (key.equals(SheetProfile.SheetText.fold(column.header()))) {
                places.add("ستون " + (column.index() + 1));
            }
        }
        return "چند ستون با نام «" + header + "» وجود دارد: " + String.join(" و ", places) + ". شماره ستون را بگویید.";
    }

    private static SheetProfile.Kind kind(SheetProfile sheet, String columnId) {
        for (SheetProfile.ColumnProfile column : sheet.columns()) {
            if (column.id().equals(columnId)) {
                return column.kind();
            }
        }
        return SheetProfile.Kind.TEXT;
    }

    private static boolean containsWord(String folded, String word) {
        return Pattern.compile("\\b" + word + "\\b").matcher(folded).find();
    }

    private static int indexOfAny(String text, String... needles) {
        int at = -1;
        for (String needle : needles) {
            int found = text.indexOf(needle);
            if (found >= 0 && (at < 0 || found < at)) {
                at = found;
            }
        }
        return at;
    }

    private record ColumnRef(SheetProfile.ColumnProfile column, String error) {
        private static ColumnRef none() {
            return new ColumnRef(null, null);
        }

        private static ColumnRef of(SheetProfile.ColumnProfile column) {
            return new ColumnRef(column, null);
        }
    }
}
