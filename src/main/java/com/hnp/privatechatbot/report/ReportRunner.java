package com.hnp.privatechatbot.report;

import com.hnp.privatechatbot.entity.DataReportRun;
import com.hnp.privatechatbot.repository.DataReportRunRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** Runs one checked report and records who ran it, with which filters, and how it ended. */
@Component
@RequiredArgsConstructor
@Slf4j
public class ReportRunner {

    /** Identity of a run for the audit trail. {@code reportId} and {@code chatbot} may be null for a trial. */
    public record Origin(Long reportId, String title, String username, String chatbot) {}

    private final ReportDatabase database;
    private final DataReportRunRepository runs;

    /**
     * @throws ReportUnavailableException after recording the failure
     */
    public ReportResult run(Origin origin, ReportSql.Parsed sql, Map<String, ReportDatabase.Binding> server,
                            ReportValues values, int rowLimit, List<String> totals) {
        Map<String, ReportDatabase.Binding> all = new HashMap<>(values.bindings());
        all.putAll(server);
        long start = System.nanoTime();
        try {
            ReportResult result = database.run(sql, all, rowLimit, totals);
            record(origin, values, start, result.rows().isEmpty() ? DataReportRun.Outcome.EMPTY
                    : DataReportRun.Outcome.OK, result.rows().size());
            return result;
        } catch (ReportUnavailableException ex) {
            record(origin, values, start, DataReportRun.Outcome.valueOf(ex.getReason().name()), 0);
            throw ex;
        }
    }

    private void record(Origin origin, ReportValues values, long start, DataReportRun.Outcome outcome, int rowCount) {
        DataReportRun run = new DataReportRun();
        run.setReportId(origin.reportId());
        run.setReportTitle(origin.title());
        run.setUsername(origin.username());
        run.setChatbotName(origin.chatbot());
        run.setFilters(describe(values.filters()));
        run.setOutcome(outcome);
        run.setRowCount(rowCount);
        run.setDurationMs((System.nanoTime() - start) / 1_000_000);
        // Without an audit entry no data leaves the report database, so a failure here fails the run.
        runs.save(run);
        log.info("Report run: reportId={}, user={}, outcome={}, rows={}, durationMs={}",
                origin.reportId(), origin.username(), outcome, rowCount, run.getDurationMs());
    }

    /** Filters as one line, such as {@code از تاریخ: 1405/07/01، مشتری: الف}. */
    static String describe(Map<String, String> filters) {
        return filters.entrySet().stream().map(e -> e.getKey() + ": " + ReportDatabase.clean(e.getValue()))
                .collect(Collectors.joining("، "));
    }
}
