package com.hnp.privatechatbot.report;

import com.hnp.privatechatbot.util.ShamsiDateUtil;
import com.hnp.privatechatbot.util.TextSearch;

import java.math.BigDecimal;
import java.sql.Types;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Turns the values suggested by the model into checked and typed values.
 *
 * <p>The model never supplies SQL. Every accepted value is bound to a prepared statement, and everything that the
 * administrator's definition does not allow becomes a question to the user.
 *
 * @param bindings  values by placeholder name
 * @param filters   Persian label and displayed value of every filter that was used
 * @param questions what the user has to clarify before the report can run
 */
public record ReportValues(Map<String, ReportDatabase.Binding> bindings, Map<String, String> filters,
                           List<String> questions) {

    private static final int MAX_TEXT = 200;
    static final int MAX_VALUES = 20;
    /** Separates the values of one parameter in {@code suggested}. */
    static final String SEPARATOR = "\n";
    private static final Pattern DATE = Pattern.compile("(\\d{4})[-/.](\\d{1,2})[-/.](\\d{1,2})(?:[T ].*)?");
    /** Words that small models write instead of leaving an unknown value out. */
    private static final Pattern NO_VALUE = Pattern.compile(
            "(?i)|null|none|n/a|unknown|any|all|undefined|\\*|-|%|همه|همهٔ موارد|نامشخص|هیچ");

    /**
     * @param conversation text the user and the assistant wrote. A free-text value that does not occur in it was
     *                     invented by the model. Null skips this check for values typed by an administrator.
     */
    public static ReportValues read(List<ReportParameter> parameters, Map<String, String> suggested, String conversation) {
        Map<String, ReportDatabase.Binding> bindings = new LinkedHashMap<>();
        Map<String, String> filters = new LinkedHashMap<>();
        List<String> questions = new ArrayList<>();
        for (ReportParameter parameter : parameters) {
            String raw = suggested.get(parameter.name());
            String value = raw == null ? "" : raw.strip();
            if (NO_VALUE.matcher(value).matches()) {
                if (parameter.required()) {
                    questions.add(ask(parameter));
                } else {
                    bindings.put(parameter.name(), new ReportDatabase.Binding(null, sqlType(parameter.type())));
                }
                continue;
            }
            try {
                if (parameter.multiple()) {
                    List<Checked> several = several(parameter, value, conversation);
                    bindings.put(parameter.name(), new ReportDatabase.Binding(
                            several.stream().map(Checked::value).toList(), sqlType(parameter.type())));
                    filters.put(parameter.label(), String.join(" یا ", several.stream().map(Checked::shown).toList()));
                    continue;
                }
                if (value.contains(SEPARATOR)) {
                    throw new IllegalArgumentException("Only one value is possible");
                }
                Checked checked = check(parameter, value, conversation);
                bindings.put(parameter.name(), new ReportDatabase.Binding(checked.value(), sqlType(parameter.type())));
                filters.put(parameter.label(), checked.shown());
            } catch (IllegalArgumentException | DateTimeException ex) {
                questions.add(ask(parameter));
            }
        }
        return new ReportValues(bindings, filters, questions);
    }

    private record Checked(Object value, String shown) {}

    /** Each value is checked like a single one. One wrong value makes the whole filter a question. */
    private static List<Checked> several(ReportParameter parameter, String value, String conversation) {
        try {
            // A number ignores spaces, so two lines would otherwise become one number.
            if (value.contains(SEPARATOR)) throw new IllegalArgumentException("Several values");
            // An accepted value may itself contain a separator.
            return List.of(check(parameter, value, conversation));
        } catch (IllegalArgumentException notOneValue) {
            String separators = parameter.type() == ReportParameter.Type.NUMBER ? "[\n;؛،]" : "[\n;؛،,]";
            Map<Object, Checked> distinct = new LinkedHashMap<>();
            for (String part : value.split(separators)) {
                if (part.isBlank()) continue;
                Checked checked = check(parameter, part.strip(), conversation);
                distinct.putIfAbsent(checked.value(), checked);
            }
            if (distinct.isEmpty() || distinct.size() > MAX_VALUES) {
                throw new IllegalArgumentException("Between 1 and " + MAX_VALUES + " values are possible");
            }
            return List.copyOf(distinct.values());
        }
    }

    private static Checked check(ReportParameter parameter, String value, String conversation) {
        if (value.length() > MAX_TEXT) {
            throw new IllegalArgumentException("Value too long");
        }
        return switch (parameter.type()) {
            case TEXT, CONTAINS -> text(parameter, value, conversation);
            case NUMBER -> {
                BigDecimal number = number(value);
                if (!parameter.allowed().isEmpty()
                        && parameter.allowed().stream().noneMatch(a -> number(a).compareTo(number) == 0)) {
                    throw new IllegalArgumentException("Value not allowed");
                }
                yield new Checked(number, number.toPlainString());
            }
            case DATE -> {
                LocalDate date = date(value, false);
                yield new Checked(date, ShamsiDateUtil.plainDate(date));
            }
            case DATE_UNTIL -> {
                // The user means the whole last day. The query compares with "<", which also works for timestamps.
                LocalDate date = date(value, true);
                yield new Checked(date.plusDays(1), ShamsiDateUtil.plainDate(date));
            }
            case SHAMSI_TEXT -> {
                String date = ShamsiDateUtil.plainDate(date(value, true));
                yield new Checked(date, date);
            }
        };
    }

    private static Checked text(ReportParameter parameter, String value, String conversation) {
        String text = latinDigits(value);
        if (!parameter.allowed().isEmpty()) {
            // The stored spelling is used, whatever letters, digits or spaces the user typed.
            String wanted = TextSearch.compact(value);
            String match = parameter.allowed().stream().filter(value::equals).findFirst()
                    .or(() -> parameter.allowed().stream().filter(a -> TextSearch.compact(a).equals(wanted)).findFirst())
                    .orElseThrow(() -> new IllegalArgumentException("Value not allowed"));
            text = match;
        } else if (conversation != null && !TextSearch.matches(value, conversation)) {
            throw new IllegalArgumentException("Value does not occur in the conversation");
        }
        if (parameter.type() == ReportParameter.Type.TEXT) {
            return new Checked(text, text);
        }
        // "_" matches one character in every supported database. It makes wildcards harmless without an escape
        // character and finds names stored with either the Arabic or the Persian letters.
        return new Checked("%" + text.replaceAll("[%_\\[\\]\\\\يیىكک]", "_") + "%", text);
    }

    static boolean isNumber(String value) {
        try {
            number(value);
            return true;
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    private static BigDecimal number(String value) {
        String plain = latinDigits(value).replaceAll("[,٬\\s]", "").replace('٫', '.');
        if (!plain.matches("[-+]?\\d{1,30}(\\.\\d{1,10})?")) {
            throw new IllegalArgumentException("Not a number");
        }
        return new BigDecimal(plain);
    }

    /** Accepts either calendar. A year before 1700 is a Shamsi year. */
    private static LocalDate date(String value, boolean monthEnd) {
        Matcher matcher = DATE.matcher(latinDigits(value));
        if (!matcher.matches()) {
            throw new IllegalArgumentException("Not a date");
        }
        int year = Integer.parseInt(matcher.group(1));
        int month = Integer.parseInt(matcher.group(2));
        int day = Integer.parseInt(matcher.group(3));
        if (year >= 1700) {
            int last = YearMonth.of(year, month).lengthOfMonth();
            return LocalDate.of(year, month, monthEnd && day <= 31 ? Math.min(day, last) : day);
        }
        // Models often write day 31 for the end of a shorter month.
        if (monthEnd && day == 31 && month > 6) day = 30;
        if (monthEnd && day == 30 && month == 12) {
            try {
                return ShamsiDateUtil.toGregorian(year, month, day);
            } catch (DateTimeException notLeap) {
                day = 29;
            }
        }
        return ShamsiDateUtil.toGregorian(year, month, day);
    }

    private static String ask(ReportParameter parameter) {
        String question = parameter.label();
        if (!parameter.allowed().isEmpty()) {
            question += " (" + String.join("، ", parameter.allowed().stream().limit(10).toList())
                    + (parameter.allowed().size() > 10 ? "، …" : "") + ")";
        } else if (parameter.type().isDate()) {
            question += " (مثال: 1405/07/01)";
        }
        return question;
    }

    private static int sqlType(ReportParameter.Type type) {
        return switch (type) {
            case TEXT, CONTAINS, SHAMSI_TEXT -> Types.VARCHAR;
            case NUMBER -> Types.NUMERIC;
            case DATE, DATE_UNTIL -> Types.DATE;
        };
    }

    private static String latinDigits(String text) {
        StringBuilder out = new StringBuilder(text.length());
        for (char c : text.toCharArray()) {
            if (c >= '۰' && c <= '۹') out.append((char) ('0' + c - '۰'));
            else if (c >= '٠' && c <= '٩') out.append((char) ('0' + c - '٠'));
            else out.append(c);
        }
        return out.toString();
    }
}
