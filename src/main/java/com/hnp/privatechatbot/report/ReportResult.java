package com.hnp.privatechatbot.report;

import java.util.List;

/**
 * Rows of one report, already converted to display text.
 *
 * @param columns   column labels of the query
 * @param rows      cell texts in column order
 * @param truncated true when the database had more rows than the limit
 */
public record ReportResult(List<String> columns, List<List<String>> rows, boolean truncated) {}
