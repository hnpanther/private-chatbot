package com.hnp.privatechatbot.report;

import com.hnp.privatechatbot.util.ShamsiDateUtil;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLRecoverableException;
import java.sql.SQLTimeoutException;
import java.sql.SQLTransientConnectionException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The only component that opens a connection to the external report database.
 *
 * <p>The pool is private and is not a Spring {@code DataSource} bean, so JPA, Flyway and the vector store can never
 * use it by accident. An unreachable database does not stop the application. An incomplete configuration does.
 * Every run uses a read-only connection, a time limit and a row limit, and ends with a rollback.
 */
@Component
@EnableConfigurationProperties(ReportDbProperties.class)
@Slf4j
public class ReportDatabase {

    /** A longer cell is cut, because one text column could otherwise fill the prompt. */
    static final int MAX_CELL = 500;

    /** Rows read for the count and the totals. A larger result gets neither, because a partial total is wrong. */
    static final int SCAN_ROWS = 50_000;

    /** A typed value for one placeholder. A {@code List} value expands to several bound values. */
    public record Binding(Object value, int nullType) {}

    private final ReportDbProperties properties;
    private final HikariDataSource pool;

    @Autowired
    public ReportDatabase(ReportDbProperties properties) {
        this.properties = properties;
        if (!properties.isEnabled()) {
            this.pool = null;
            return;
        }
        validate(properties);
        this.pool = open(properties);
        log.info("Report database configured: type={}, queryTimeout={}, maxRows={}, poolSize={}",
                properties.getType(), properties.getQueryTimeout(), properties.getMaxRows(), properties.getPoolSize());
    }

    /** Tests replace the vendor database with an in-memory one. */
    ReportDatabase(ReportDbProperties properties, HikariDataSource pool) {
        this.properties = properties;
        this.pool = pool;
    }

    public boolean isEnabled() {
        return pool != null;
    }

    public ReportDbProperties.Type type() {
        return properties.getType();
    }

    /** Row limit of a report. Its own limit may only lower the configured one. */
    public int rowLimit(Integer own) {
        return own == null || own <= 0 ? properties.getMaxRows() : Math.min(own, properties.getMaxRows());
    }

    public int maxRows() {
        return properties.getMaxRows();
    }

    /** Opens a connection and returns the product name and version for the status card. */
    public String describe() {
        try (Connection connection = connection()) {
            var meta = connection.getMetaData();
            return meta.getDatabaseProductName() + " " + meta.getDatabaseProductVersion().lines().findFirst().orElse("");
        } catch (SQLException ex) {
            throw translate(ex);
        }
    }

    /**
     * Runs one parsed report with bound values.
     *
     * <p>Rows beyond {@code rowLimit} are only counted and added up. Reading them in Java instead of wrapping the
     * query keeps ORDER BY and WITH working, which SQL Server refuses inside a subquery.
     *
     * @param totals names of the columns to add up
     * @throws ReportUnavailableException when the database is unreachable, too slow or rejects the query
     */
    public ReportResult run(ReportSql.Parsed sql, Map<String, Binding> values, int rowLimit,
                            List<String> totals) {
        StringBuilder text = new StringBuilder(sql.literals().getFirst());
        List<Binding> bound = new ArrayList<>();
        for (int i = 0; i < sql.names().size(); i++) {
            Binding binding = values.get(sql.names().get(i));
            if (binding == null) {
                throw new IllegalStateException("No value for report parameter " + sql.names().get(i));
            }
            if (binding.value() instanceof List<?> list) {
                if (list.isEmpty()) {
                    throw new IllegalStateException("Empty list for report parameter " + sql.names().get(i));
                }
                // "(:x IS NULL OR column IN (:x))" needs all values in the list but only one in the comparison.
                List<?> used = ReportSql.beforeIsNull(sql, i) ? list.subList(0, 1) : list;
                used.forEach(item -> bound.add(new Binding(item, binding.nullType())));
                text.append("?" + ",?".repeat(used.size() - 1));
            } else {
                bound.add(binding);
                text.append('?');
            }
            text.append(sql.literals().get(i + 1));
        }

        int timeoutSeconds = seconds(properties.getQueryTimeout());
        try (Connection connection = connection()) {
            limitNetworkWait(connection, timeoutSeconds + 5);
            try {
                if (type() == ReportDbProperties.Type.ORACLE) {
                    // The driver only treats setReadOnly as a hint. This makes the server refuse changes.
                    try (Statement statement = connection.createStatement()) {
                        statement.execute("SET TRANSACTION READ ONLY");
                    }
                }
                try (PreparedStatement statement = connection.prepareStatement(text.toString())) {
                    statement.setQueryTimeout(timeoutSeconds);
                    statement.setMaxRows(Math.max(rowLimit, SCAN_ROWS) + 1);
                    // The MySQL driver keeps the whole result in memory unless it gets this special value.
                    statement.setFetchSize(type() == ReportDbProperties.Type.MYSQL ? Integer.MIN_VALUE : 500);
                    for (int i = 0; i < bound.size(); i++) {
                        bind(statement, i + 1, bound.get(i));
                    }
                    long deadline = System.nanoTime() + properties.getQueryTimeout().toNanos();
                    try (ResultSet rows = statement.executeQuery()) {
                        return read(rows, rowLimit, totals, deadline);
                    }
                }
            } finally {
                rollback(connection);
            }
        } catch (SQLException ex) {
            throw translate(ex);
        }
    }

    @PreDestroy
    void close() {
        if (pool != null) pool.close();
    }

    private Connection connection() throws SQLException {
        if (pool == null) {
            throw new ReportUnavailableException(ReportUnavailableException.Reason.UNREACHABLE,
                    "The report database is disabled", null);
        }
        return pool.getConnection();
    }

    private static void validate(ReportDbProperties p) {
        if (p.getType() == null || p.getUrl().isBlank() || p.getUsername().isBlank()) {
            throw new IllegalStateException("app.report-db.enabled=true needs app.report-db.type, url and username");
        }
        if (!p.getUrl().startsWith(p.getType().urlPrefix)) {
            // The URL itself may contain credentials, so it is not repeated here.
            throw new IllegalStateException("app.report-db.url must start with " + p.getType().urlPrefix
                    + " when app.report-db.type is " + p.getType());
        }
        if (p.getMaxRows() < 1 || p.getMaxRows() > 5_000 || p.getPoolSize() < 1
                || p.getQueryTimeout().toMillis() < 1_000 || p.getConnectTimeout().toMillis() < 1_000) {
            throw new IllegalStateException("app.report-db needs max-rows from 1 to 5000, pool-size of at least 1 "
                    + "and timeouts of at least 1s");
        }
    }

    private static HikariDataSource open(ReportDbProperties p) {
        HikariConfig config = new HikariConfig();
        config.setPoolName("report-db");
        config.setDriverClassName(p.getType().driver);
        config.setJdbcUrl(p.getUrl());
        config.setUsername(p.getUsername());
        config.setPassword(p.getPassword());
        config.setReadOnly(true);
        // PostgreSQL and MySQL enforce the read-only mode only inside a transaction.
        config.setAutoCommit(false);
        config.setMaximumPoolSize(p.getPoolSize());
        config.setMinimumIdle(0);
        config.setIdleTimeout(Duration.ofMinutes(2).toMillis());
        config.setConnectionTimeout(p.getConnectTimeout().toMillis());
        config.setValidationTimeout(Math.min(p.getConnectTimeout().toMillis(), 3_000));
        // Connect on first use, so an unreachable report database never delays the start.
        config.setInitializationFailTimeout(-1);
        return new HikariDataSource(config);
    }

    /** The statement timeout needs an answering server. This limit also covers a dead network path. */
    private static void limitNetworkWait(Connection connection, int seconds) throws SQLException {
        try {
            connection.setNetworkTimeout(Runnable::run, seconds * 1000);
        } catch (SQLFeatureNotSupportedException ex) {
            log.debug("The report database driver has no network timeout");
        }
    }

    private static void rollback(Connection connection) {
        try {
            connection.rollback();
        } catch (SQLException ex) {
            log.debug("Rollback on the report database failed, the pool discards the connection: {}", ex.getSQLState());
        }
    }

    private static void bind(PreparedStatement statement, int index, Binding binding) throws SQLException {
        switch (binding.value()) {
            case null -> statement.setNull(index, binding.nullType());
            case String text -> statement.setString(index, text);
            case BigDecimal number -> statement.setBigDecimal(index, number);
            case LocalDate date -> statement.setObject(index, date);
            default -> throw new IllegalStateException("Unsupported report value: " + binding.value().getClass());
        }
    }

    /** Adds up the chosen columns. A column with another type than a number is reported instead of guessed. */
    private static final class Totals {
        private final Map<Integer, BigDecimal> sums = new java.util.TreeMap<>();
        private final Map<Integer, Long> nonNullCounts = new java.util.HashMap<>();
        private final List<String> columns;
        private final List<String> invalid = new ArrayList<>();
        private long count;

        Totals(List<String> columns, List<String> wanted) {
            this.columns = columns;
            for (String name : wanted) {
                String target = clean(name);
                List<Integer> matches = java.util.stream.IntStream.range(0, columns.size())
                        .filter(i -> columns.get(i).equalsIgnoreCase(target))
                        .boxed().toList();
                // Reject missing or ambiguous duplicate column aliases instead of silently summing the first match (A36).
                if (matches.size() != 1) {
                    invalid.add(name);
                } else {
                    int idx = matches.getFirst() + 1;
                    sums.put(idx, BigDecimal.ZERO);
                    nonNullCounts.put(idx, 0L);
                }
            }
        }

        void add(ResultSet rows) throws SQLException {
            count++;
            for (int index : List.copyOf(sums.keySet())) {
                Object value = rows.getObject(index);
                if (value == null) continue;
                if (value instanceof Number number && !number.toString().matches(".*[a-zA-Z]{2}.*")) {
                    sums.merge(index, new BigDecimal(number.toString()), BigDecimal::add);
                    nonNullCounts.merge(index, 1L, Long::sum);
                } else {
                    sums.remove(index);
                    nonNullCounts.remove(index);
                    invalid.add(columns.get(index - 1));
                }
            }
        }

        ReportResult.Summary summary() {
            Map<String, String> shown = new java.util.LinkedHashMap<>();
            sums.forEach((index, sum) -> {
                // Only report a numeric sum when at least one non-null value existed (distinguish all-null from 0, A36).
                if (nonNullCounts.getOrDefault(index, 0L) > 0L) {
                    shown.put(columns.get(index - 1), plain(sum));
                }
            });
            return new ReportResult.Summary(count, shown);
        }
    }

    private static ReportResult read(ResultSet rows, int rowLimit, List<String> wanted, long deadline) throws SQLException {
        ResultSetMetaData meta = rows.getMetaData();
        List<String> columns = new ArrayList<>();
        for (int i = 1; i <= meta.getColumnCount(); i++) {
            columns.add(clean(meta.getColumnLabel(i)));
        }
        List<List<String>> result = new ArrayList<>();
        Totals totals = new Totals(columns, wanted);
        while (rows.next()) {
            totals.add(rows);
            if (result.size() == rowLimit) {
                boolean complete = scanRest(rows, totals, deadline);
                return new ReportResult(columns, result, true, complete ? totals.summary() : null, totals.invalid);
            }
            List<String> cells = new ArrayList<>(columns.size());
            for (int i = 1; i <= columns.size(); i++) {
                cells.add(cell(rows, i, meta.getColumnType(i)));
            }
            result.add(cells);
        }
        return new ReportResult(columns, result, false, totals.summary(), totals.invalid);
    }

    /** The rows for the answer are already read, so a slow or failing rest only costs the totals. */
    private static boolean scanRest(ResultSet rows, Totals totals, long deadline) {
        try {
            while (rows.next()) {
                totals.add(rows);
                if (totals.count > SCAN_ROWS || System.nanoTime() > deadline) return false;
            }
            return totals.count <= SCAN_ROWS;
        } catch (SQLException ex) {
            log.warn("Report totals skipped: sqlState={}, vendorCode={}", ex.getSQLState(), ex.getErrorCode());
            return false;
        }
    }

    private static String plain(BigDecimal number) {
        return number.signum() == 0 ? "0" : number.stripTrailingZeros().toPlainString();
    }

    /** Dates are shown in the Shamsi calendar and numbers without exponent or padding zeros. */
    private static String cell(ResultSet rows, int index, int sqlType) throws SQLException {
        switch (sqlType) {
            case Types.BINARY, Types.VARBINARY, Types.LONGVARBINARY, Types.BLOB -> {
                return "(دادهٔ دودویی)";
            }
            case Types.DATE -> {
                LocalDate date = rows.getObject(index, LocalDate.class);
                return date == null ? "" : ShamsiDateUtil.plainDate(date);
            }
            // The Oracle DATE type has a time and is also reported as a timestamp.
            case Types.TIMESTAMP -> {
                java.sql.Timestamp time = rows.getTimestamp(index);
                return time == null ? "" : dateTime(time.toLocalDateTime());
            }
            default -> {
                // Other types are read by value below.
            }
        }
        Object value = rows.getObject(index);
        return switch (value) {
            case null -> "";
            case BigDecimal number -> plain(number);
            case Double number when Double.isFinite(number) -> BigDecimal.valueOf(number).stripTrailingZeros().toPlainString();
            case Float number when Float.isFinite(number) -> new BigDecimal(number.toString()).stripTrailingZeros().toPlainString();
            case LocalDateTime time -> dateTime(time);
            case OffsetDateTime time -> dateTime(time.toLocalDateTime());
            case java.sql.Date date -> ShamsiDateUtil.plainDate(date.toLocalDate());
            case Boolean flag -> flag ? "بله" : "خیر";
            // Covers text, CLOB and vendor types such as the Oracle and SQL Server timestamps with a zone.
            default -> clean(rows.getString(index));
        };
    }

    private static String dateTime(LocalDateTime time) {
        String date = ShamsiDateUtil.plainDate(time.toLocalDate());
        return time.toLocalTime().toSecondOfDay() == 0 ? date
                : date + " " + String.format(java.util.Locale.ROOT, "%02d:%02d", time.getHour(), time.getMinute());
    }

    /** One line without the characters that would break the answer table. */
    static String clean(String text) {
        if (text == null) return "";
        String line = text.replaceAll("[\\p{Cntrl}\\s]+", " ").replace('|', '¦').replace('`', '\'').strip();
        return line.length() <= MAX_CELL ? line : line.substring(0, MAX_CELL) + "…";
    }

    private static int seconds(Duration duration) {
        return (int) Math.max(1, duration.toSeconds());
    }

    /** Drivers report a timeout and a lost connection in different ways. */
    private static ReportUnavailableException translate(SQLException ex) {
        ReportUnavailableException.Reason reason = ReportUnavailableException.Reason.FAILED;
        for (Throwable cause = ex; cause != null; cause = cause.getCause()) {
            if (!(cause instanceof SQLException sql)) continue;
            String state = sql.getSQLState() == null ? "" : sql.getSQLState();
            // 57014 is a cancelled PostgreSQL statement, HY008 a cancelled SQL Server statement.
            if (sql instanceof SQLTimeoutException || state.equals("57014") || state.equals("HY008")) {
                reason = ReportUnavailableException.Reason.TIMEOUT;
                break;
            }
            // Class 28 is a refused sign-in. The user can do as little about it as about a missing server.
            if (sql instanceof SQLTransientConnectionException || sql instanceof SQLNonTransientConnectionException
                    || sql instanceof SQLRecoverableException || state.startsWith("08") || state.startsWith("28")) {
                reason = ReportUnavailableException.Reason.UNREACHABLE;
            }
        }
        log.warn("Report database failure: reason={}, sqlState={}, vendorCode={}", reason, ex.getSQLState(), ex.getErrorCode());
        Throwable root = ex;
        while (root.getCause() != null && root.getCause() != root) root = root.getCause();
        return new ReportUnavailableException(reason, root.getMessage(), ex);
    }
}
