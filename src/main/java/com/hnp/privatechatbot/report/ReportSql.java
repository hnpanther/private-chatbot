package com.hnp.privatechatbot.report;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Checks the SQL text of a report and splits it at its {@code :name} placeholders.
 *
 * <p>The checks catch mistakes and obvious misuse by an administrator. They do not replace the main safeguard,
 * which is a database account that can only read the approved views.
 */
public final class ReportSql {

    /** Codes of the departments that the current user may see. Bound as a list. */
    public static final String ALLOWED_DEPARTMENTS = "allowed_departments";

    /** Sign-in name of the current user. */
    public static final String CURRENT_USERNAME = "current_username";

    /** Filled by the server from the account. The model never learns about these names. */
    public static final Set<String> SERVER_PARAMETERS = Set.of(ALLOWED_DEPARTMENTS, CURRENT_USERNAME);

    static final int MAX_LENGTH = 20_000;

    /** SQL Server runs several statements without a separator, so these words are refused anywhere outside quotes. */
    private static final Set<String> FORBIDDEN = Set.of("insert", "update", "delete", "merge", "upsert", "drop", "alter",
            "create", "truncate", "exec", "execute", "call", "grant", "revoke", "deny", "into", "declare", "begin",
            "commit", "rollback", "savepoint", "use", "shutdown", "dbcc", "backup", "restore", "kill", "reconfigure",
            "waitfor", "bulk", "openrowset", "openquery", "opendatasource", "copy", "vacuum", "lock", "handler",
            "load_file", "xp_cmdshell", "sp_executesql", "pg_sleep", "dblink", "lo_import", "lo_export", "set_config");

    private static final Pattern IS_NULL = Pattern.compile("(?i)\\s*\\bIS\\s+(?:NOT\\s+)?NULL\\b");
    private static final Pattern IN_OPEN = Pattern.compile("(?i)\\bIN\\s*\\(\\s*$");
    private static final Pattern START = Pattern.compile("(?is)^(select|with)\\b.*");

    /** Text around the placeholders. {@code literals} has one element more than {@code names}. */
    public record Parsed(List<String> literals, List<String> names) {

        /** Distinct placeholder names in order of appearance. */
        public Set<String> parameters() {
            return new LinkedHashSet<>(names);
        }
    }

    private ReportSql() {
    }

    /**
     * Validates one statement for the given database.
     *
     * @throws IllegalArgumentException with a Persian explanation for the administrator
     */
    public static Parsed parse(String text, ReportDbProperties.Type type) {
        String sql = text == null ? "" : text.strip();
        if (sql.endsWith(";")) {
            sql = sql.substring(0, sql.length() - 1).stripTrailing();
        }
        if (sql.isEmpty()) {
            throw new IllegalArgumentException("متن گزارش خالی است.");
        }
        if (sql.length() > MAX_LENGTH) {
            throw new IllegalArgumentException("متن گزارش بیش از اندازه بلند است.");
        }
        if (!START.matcher(sql).matches()) {
            throw new IllegalArgumentException("گزارش باید با SELECT یا WITH شروع شود.");
        }

        List<String> literals = new ArrayList<>();
        List<String> names = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        int i = 0;
        while (i < sql.length()) {
            char c = sql.charAt(i);
            char next = i + 1 < sql.length() ? sql.charAt(i + 1) : '\0';
            if (c == '\'' || c == '"' || c == '`' || (c == '[' && type == ReportDbProperties.Type.SQLSERVER)) {
                int end = endOfQuote(sql, i, c == '[' ? ']' : c);
                current.append(sql, i, end);
                i = end;
            } else if (c == ';') {
                throw new IllegalArgumentException("هر گزارش فقط یک دستور SELECT دارد. نویسهٔ ; را بردارید.");
            } else if ((c == '-' && next == '-') || (c == '/' && next == '*') || c == '#') {
                throw new IllegalArgumentException("توضیح (comment) و نویسهٔ # در متن گزارش مجاز نیست.");
            } else if (c == '?' || c == '$' || c == '\\' || c == '@') {
                throw new IllegalArgumentException("نویسهٔ " + c + " مجاز نیست. پارامتر را به شکل :name بنویسید.");
            } else if (c == ':' && next == ':') {
                current.append("::");
                i += 2;
            } else if (c == ':' && isNameStart(next)) {
                int end = i + 1;
                while (end < sql.length() && isNamePart(sql.charAt(end))) end++;
                names.add(sql.substring(i + 1, end).toLowerCase(Locale.ROOT));
                literals.add(current.toString());
                current.setLength(0);
                i = end;
            } else if (Character.isLetter(c) || c == '_') {
                int end = i;
                while (end < sql.length() && (Character.isLetterOrDigit(sql.charAt(end)) || sql.charAt(end) == '_')) end++;
                String word = sql.substring(i, end);
                if (FORBIDDEN.contains(word.toLowerCase(Locale.ROOT))) {
                    throw new IllegalArgumentException("واژهٔ " + word.toUpperCase(Locale.ROOT)
                            + " در گزارش مجاز نیست. اگر نام ستون است آن را داخل علامت نقل‌قول همان دیتابیس بگذارید.");
                }
                current.append(word);
                i = end;
            } else {
                current.append(c);
                i++;
            }
        }
        literals.add(current.toString());
        return new Parsed(List.copyOf(literals), List.copyOf(names));
    }

    /** True when the placeholder at {@code index} is only compared with NULL, as in {@code :x IS NULL}. */
    static boolean beforeIsNull(Parsed sql, int index) {
        return IS_NULL.matcher(sql.literals().get(index + 1)).lookingAt();
    }

    /** A list of values works only inside {@code IN (:name)}. Any other use would silently ignore all but one. */
    static boolean acceptsSeveral(Parsed sql, String name) {
        boolean listed = false;
        for (int i = 0; i < sql.names().size(); i++) {
            if (!sql.names().get(i).equals(name) || beforeIsNull(sql, i)) continue;
            if (!IN_OPEN.matcher(sql.literals().get(i)).find() || !sql.literals().get(i + 1).stripLeading().startsWith(")")) {
                return false;
            }
            listed = true;
        }
        return listed;
    }

    /** A doubled closing character is an escaped one. A backslash is refused because databases read it differently. */
    private static int endOfQuote(String sql, int start, char close) {
        for (int i = start + 1; i < sql.length(); i++) {
            char c = sql.charAt(i);
            if (c == '\\') {
                throw new IllegalArgumentException("نویسهٔ \\ در متن گزارش مجاز نیست.");
            }
            if (c == close) {
                if (i + 1 < sql.length() && sql.charAt(i + 1) == close) {
                    i++;
                } else {
                    return i + 1;
                }
            }
        }
        throw new IllegalArgumentException("یک علامت نقل‌قول یا براکت بسته نشده است.");
    }

    private static boolean isNameStart(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_';
    }

    private static boolean isNamePart(char c) {
        return isNameStart(c) || (c >= '0' && c <= '9');
    }
}
