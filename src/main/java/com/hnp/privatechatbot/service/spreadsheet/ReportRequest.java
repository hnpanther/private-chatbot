package com.hnp.privatechatbot.service.spreadsheet;

/**
 * What the user asked to publish from a stored calculation: language, formats, and an optional period.
 * This is not a calculation plan and it cannot name a file path.
 */
public record ReportRequest(
        boolean requested,
        boolean revision,
        boolean confirm,
        boolean xlsx,
        boolean pdf,
        String language,
        String periodStart,
        String periodEnd,
        String clarification) {

    /** Reads a chat question. Excel-only download stays a Phase 7 export, not a report. */
    public static ReportRequest parse(String question) {
        String folded = SheetProfile.SheetText.fold(question);
        String soft = folded.replace('\u0623', '\u0627').replace('\u0625', '\u0627').replace('\u0622', '\u0627');
        boolean revision = soft.contains("نسخه جدید") || folded.contains("اصلاح گزارش") || folded.contains("revise");
        boolean confirm = soft.contains("تایید گزارش") || folded.contains("confirm report");
        boolean pdf = folded.contains("pdf") || folded.contains("پیدیاف") || folded.contains("پی دی اف");
        boolean xlsx = folded.contains("xlsx") || folded.contains("اکسل") || folded.contains("excel");
        boolean both = folded.contains("هر دو") || folded.contains("both") || (pdf && xlsx);
        boolean requested = revision || confirm || folded.contains("گزارش") || pdf;
        String language = folded.contains("انگلیسی") || folded.contains("english") ? "en" : "fa";
        String[] bounds = AnalysisPlanner.periodBounds(folded);
        String start = bounds == null ? null : bounds[0];
        String end = bounds == null ? null : bounds[1];
        if (!requested) {
            return new ReportRequest(false, false, false, false, false, language, start, end, null);
        }
        if (start != null && start.compareTo(end) > 0) {
            return new ReportRequest(true, revision, confirm, false, false, language, start, end, "بازه نامعتبر است.");
        }
        if (both) {
            return new ReportRequest(true, revision, confirm, true, true, language, start, end, null);
        }
        if (pdf) {
            return new ReportRequest(true, revision, confirm, false, true, language, start, end, null);
        }
        if (xlsx) {
            return new ReportRequest(true, revision, confirm, true, false, language, start, end, null);
        }
        if (confirm || revision) {
            return new ReportRequest(true, revision, confirm, true, true, language, start, end, null);
        }
        return new ReportRequest(true, revision, confirm, false, false, language, start, end,
                "کدام خروجی را می‌خواهید: اکسل، پی‌دی‌اف، یا هر دو؟");
    }
}
