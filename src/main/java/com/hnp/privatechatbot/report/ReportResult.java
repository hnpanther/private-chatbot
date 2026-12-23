package com.hnp.privatechatbot.report;

import java.util.List;
import java.util.Map;

/**
 * Rows of one report, already converted to display text.
 *
 * @param columns       column labels of the query
 * @param rows          cell texts in column order
 * @param truncated     true when the database had more rows than the limit
 * @param summary       figures over all rows, or null when there were too many rows to read
 * @param invalidTotals columns that should be added up but are missing or do not contain numbers
 */
public record ReportResult(List<String> columns, List<List<String>> rows, boolean truncated, Summary summary,
                           List<String> invalidTotals) {

    /**
     * Exact figures that also cover the rows beyond the limit.
     *
     * @param count number of rows
     * @param sums  total by column label
     */
    public record Summary(long count, Map<String, String> sums) {}
}
