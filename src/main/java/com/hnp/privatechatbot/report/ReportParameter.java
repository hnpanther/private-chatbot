package com.hnp.privatechatbot.report;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.List;

/**
 * One value that the model may supply for a report. The administrator defines it and the server validates it.
 *
 * @param name     placeholder name in the SQL text, without the colon
 * @param label    Persian name shown to the user
 * @param type     conversion and validation rule
 * @param required when false, a missing value is bound as SQL {@code NULL}
 * @param allowed  accepted values, empty when every value of the type is accepted
 * @param hint     optional explanation for the model
 * @param multiple accepts several values, for a query with {@code IN (:name)}
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ReportParameter(String name, String label, Type type, boolean required, List<String> allowed,
                              String hint, boolean multiple) {

    /** A parameter with one value. */
    public ReportParameter(String name, String label, Type type, boolean required, List<String> allowed, String hint) {
        this(name, label, type, required, allowed, hint, false);
    }

    /** How a value is read, checked and bound. */
    public enum Type {
        TEXT("متن دقیق"),
        CONTAINS("بخشی از متن (با LIKE)"),
        NUMBER("عدد"),
        DATE("تاریخ"),
        DATE_UNTIL("تاریخ پایان بازه (با < استفاده شود)"),
        SHAMSI_TEXT("تاریخ شمسی متنی مثل 1405/07/01");

        private final String titleFa;

        Type(String titleFa) {
            this.titleFa = titleFa;
        }

        public String getTitleFa() {
            return titleFa;
        }

        /** Ranges and patterns have no list form in SQL. */
        boolean allowsSeveral() {
            return this == TEXT || this == NUMBER;
        }

        boolean isDate() {
            return this == DATE || this == DATE_UNTIL || this == SHAMSI_TEXT;
        }
    }

    public ReportParameter {
        name = name == null ? "" : name.strip().toLowerCase(java.util.Locale.ROOT);
        label = label == null || label.isBlank() ? name : label.strip();
        type = type == null ? Type.TEXT : type;
        allowed = allowed == null ? List.of()
                : allowed.stream().filter(v -> v != null && !v.isBlank()).map(String::strip).distinct().toList();
        hint = hint == null ? "" : hint.strip();
    }
}
