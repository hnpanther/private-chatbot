package com.hnp.privatechatbot.service.spreadsheet;

import java.util.List;

/**
 * Allowlisted calculation. Column ids are already resolved. There is no SQL or script in this plan.
 */
public record AnalysisPlan(String sheet, List<String> groupColumnIds, List<Measure> measures, List<Filter> filters) {

    public enum Fn {
        COUNT, SUM, AVG, MIN, MAX
    }

    public enum Op {
        EQ, GT, GTE, LT, LTE, CONTAINS
    }

    /** One aggregate. {@code columnId} is empty for a row count. */
    public record Measure(Fn fn, String columnId) {
    }

    /** One typed comparison. The value is the user's text, not an expression. */
    public record Filter(String columnId, Op op, String value) {
    }
}
