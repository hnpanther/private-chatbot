package com.hnp.privatechatbot.report;

import com.hnp.privatechatbot.report.ReportDbProperties.Type;
import com.hnp.privatechatbot.util.ShamsiDateUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static com.hnp.privatechatbot.report.ReportParameter.Type.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** SQL text checks, placeholder parsing, value validation and the start-up checks of the connection settings. */
class ReportSqlAndValuesTest {

    @Test
    void placeholdersAreFoundOutsideQuotesOnly() {
        var parsed = ReportSql.parse("""
                WITH x AS (SELECT ':no' AS a, "b:no" AS b, now()::date AS c FROM v WHERE d >= :From_Date)
                SELECT * FROM x WHERE (:name IS NULL OR a LIKE :name) AND note <> 'it''s; -- drop';
                """, Type.POSTGRESQL);
        assertThat(parsed.names()).containsExactly("from_date", "name", "name");
        assertThat(parsed.parameters()).containsExactly("from_date", "name");
        assertThat(String.join("?", parsed.literals())).contains("now()::date", "d >= ?)", "'it''s; -- drop'").doesNotEndWith(";");
        assertThat(ReportSql.parse("SELECT [update], [a:b] FROM v WHERE c = :c", Type.SQLSERVER).names()).containsExactly("c");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "DELETE FROM v", "SELECT 1; DROP TABLE v", "SELECT 1 DROP TABLE v", "SELECT * INTO x FROM v",
            "SELECT 1 /* a */", "SELECT 1 -- a", "SELECT 'a", "SELECT ? FROM v", "SELECT 1 EXEC sp_who", "SELECT $$a$$",
            "SELECT 'a\\' OR 1=1 --'", "WITH d AS (DELETE FROM v RETURNING *) SELECT * FROM d", "SELECT * FROM v FOR UPDATE",
            "SELECT pg_sleep(100)", "SELECT 1 WAITFOR DELAY '1:00'", "SELECT * FROM v WHERE a = @a", "SELECTED FROM v"})
    void anythingButOneSelectIsRefused(String sql) {
        assertThatThrownBy(() -> ReportSql.parse(sql, Type.SQLSERVER)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void shamsiConversionAgreesWithTheReverseForEveryDay() {
        for (LocalDate day = LocalDate.of(2020, 1, 1); day.isBefore(LocalDate.of(2036, 1, 1)); day = day.plusDays(1)) {
            int[] j = ShamsiDateUtil.toJalali(day.getYear(), day.getMonthValue(), day.getDayOfMonth());
            assertThat(ShamsiDateUtil.toGregorian(j[0], j[1], j[2])).isEqualTo(day);
        }
        assertThatThrownBy(() -> ShamsiDateUtil.toGregorian(1405, 7, 31)).isInstanceOf(DateTimeException.class);
    }

    @Test
    void datesAcceptBothCalendarsAndTheLastDayIsIncluded() {
        var values = read(List.of(parameter("a", DATE), parameter("b", DATE_UNTIL), parameter("c", SHAMSI_TEXT),
                parameter("d", DATE)), Map.of("a", "۱۴۰۵/۰۷/۰۱", "b", "1405-7-31", "c", "2026-09-23", "d", "2026-09-23"));
        assertThat(values.questions()).isEmpty();
        assertThat(values.bindings().get("a").value()).isEqualTo(LocalDate.of(2026, 9, 23));
        // Mehr has 30 days, and the query compares with "<".
        assertThat(values.bindings().get("b").value()).isEqualTo(LocalDate.of(2026, 10, 23));
        assertThat(values.filters()).containsEntry("b", "1405/07/30").containsEntry("c", "1405/07/01");
        assertThat(values.bindings().get("d")).isEqualTo(values.bindings().get("a"));
        assertThat(read(List.of(parameter("a", DATE_UNTIL)), Map.of("a", "1405/12/30")).filters()).containsEntry("a", "1405/12/29");
        assertThat(read(List.of(parameter("a", DATE)), Map.of("a", "مهر")).questions()).singleElement().asString().contains("1405/07/01");
        assertThat(read(List.of(parameter("a", DATE)), Map.of("a", "1405/13/01")).questions()).hasSize(1);
    }

    @Test
    void textIsLiteralForLikeAndMustComeFromTheConversation() {
        var contains = parameter("customer", CONTAINS);
        var values = ReportValues.read(List.of(contains), Map.of("customer", "شركت 100%_كاوه"), "فروش به شرکت ۱۰۰%_کاوه چقدر بود؟");
        assertThat(values.questions()).isEmpty();
        assertThat((String) values.bindings().get("customer").value()).isEqualTo("%شر_ت 100___اوه%");

        // Invented by the model, so the user is asked, even for an optional filter.
        assertThat(ReportValues.read(List.of(new ReportParameter("customer", "مشتری", TEXT, false, List.of(), "")),
                Map.of("customer", "فولاد"), "فروش مهر چقدر بود؟").questions()).containsExactly("مشتری");
    }

    @Test
    void allowedValuesUseTheStoredSpellingAndNumbersAreNormalized() {
        var state = new ReportParameter("state", "وضعیت", TEXT, true, List.of("تأیید شده", "باز"), "");
        var number = new ReportParameter("amount", "مبلغ", NUMBER, true, List.of(), "");
        var values = ReportValues.read(List.of(state, number), Map.of("state", "تاييد شده", "amount", "۱۲٬۵۰۰٫۵"), "");
        assertThat(values.bindings().get("state").value()).isEqualTo("تأیید شده");
        assertThat(values.bindings().get("amount").value()).isEqualTo(new BigDecimal("12500.5"));
        var rejected = new ReportParameter("stage", "مرحله", TEXT, true, List.of("رد شده", "تأیید شده"), "");
        for (String typed : List.of("ردشده", "رد‌شده", " رد  شده ")) {
            assertThat(ReportValues.read(List.of(rejected), Map.of("stage", typed), "").bindings().get("stage").value())
                    .isEqualTo("رد شده");
        }
        assertThat(ReportValues.read(List.of(rejected), Map.of("stage", "شده"), "").questions()).hasSize(1);
        var bad = ReportValues.read(List.of(state, number), Map.of("state", "' OR 1=1", "amount", "1 OR 1=1"), "");
        assertThat(bad.questions()).containsExactly("وضعیت (تأیید شده، باز)", "مبلغ");
    }

    @Test
    void severalValuesAreCheckedOneByOne() {
        var state = new ReportParameter("state", "وضعیت", TEXT, false, List.of("رد شده", "لغو شده", "باز، فوری"), "", true);
        assertThat(ReportValues.read(List.of(state), Map.of("state", "ردشده\nلغو شده\nرد شده"), "").bindings().get("state").value())
                .isEqualTo(List.of("رد شده", "لغو شده"));
        assertThat(ReportValues.read(List.of(state), Map.of("state", "باز، فوری"), "").filters()).containsEntry("وضعیت", "باز، فوری");
        assertThat(ReportValues.read(List.of(state), Map.of("state", "رد شده، ناشناخته"), "").questions()).hasSize(1);
        assertThat(ReportValues.read(List.of(state), Map.of("state", "همه"), "").bindings().get("state").value()).isNull();
        var number = new ReportParameter("code", "کد", NUMBER, true, List.of(), "", true);
        assertThat(ReportValues.read(List.of(number), Map.of("code", "1,200\n۳"), "").bindings().get("code").value())
                .isEqualTo(List.of(new BigDecimal("1200"), new BigDecimal("3")));
        var free = new ReportParameter("name", "نام", TEXT, true, List.of(), "", true);
        assertThat(ReportValues.read(List.of(free), Map.of("name", "الف\nفولاد"), "فروش الف").questions()).containsExactly("نام");
    }

    @Test
    void listParametersNeedAnInClause() {
        for (String good : List.of("x IN (:a)", "(:a IS NULL OR x in ( :a ))", "x NOT IN (:a)")) {
            assertThat(ReportSql.acceptsSeveral(ReportSql.parse("SELECT 1 FROM t WHERE " + good, Type.POSTGRESQL), "a")).as(good).isTrue();
        }
        for (String bad : List.of("x = :a", "x IN (:a) OR y = :a", ":a IS NULL", "x IN (1, :a)", "x IN (:a, 2)", "min(:a) = 1")) {
            assertThat(ReportSql.acceptsSeveral(ReportSql.parse("SELECT 1 FROM t WHERE " + bad, Type.POSTGRESQL), "a")).as(bad).isFalse();
        }
    }

    @Test
    void missingValuesAreAskedOrBoundAsNull() {
        var values = read(List.of(parameter("a", DATE), new ReportParameter("b", "b", TEXT, false, null, null)), Map.of("b", "همه"));
        assertThat(values.questions()).hasSize(1);
        assertThat(values.bindings().get("b").value()).isNull();
        assertThat(values.filters()).isEmpty();
    }

    @Test
    void plannerReplyIsReadFromFencesAndSurroundingText() {
        assertThat(ReportPlanner.firstObject("Sure:\n```json\n{\"report\": 3, \"values\": {\"a\": \"}\"}}\n``` done").path("report").asInt()).isEqualTo(3);
        assertThat(ReportPlanner.firstObject("no report")).isNull();
        assertThat(ReportPlanner.firstObject("{broken")).isNull();
        assertThat(ReportPlanner.shorten("start" + "x".repeat(5000) + "filters")).startsWith("start").endsWith("filters").hasSizeLessThan(800);
    }

    @Test
    void wrongSettingsStopTheStartWithoutPrintingTheUrl() {
        ReportDbProperties p = new ReportDbProperties();
        new ReportDatabase(p).close();
        p.setEnabled(true);
        assertThatThrownBy(() -> new ReportDatabase(p)).hasMessageContaining("app.report-db.type");
        p.setUsername("reader");
        p.setType(Type.SQLSERVER);
        p.setUrl("jdbc:postgresql://db/x?password=hidden");
        assertThatThrownBy(() -> new ReportDatabase(p)).hasMessageContaining("jdbc:sqlserver:").hasMessageNotContaining("hidden");
    }

    /** Every bundled driver loads, and a missing server neither stops the start nor blocks for long. */
    @ParameterizedTest
    @ValueSource(strings = {"POSTGRESQL jdbc:postgresql://127.0.0.1:1/x", "SQLSERVER jdbc:sqlserver://127.0.0.1:1;databaseName=x",
            "ORACLE jdbc:oracle:thin:@//127.0.0.1:1/x", "MYSQL jdbc:mysql://127.0.0.1:1/x"})
    void unreachableServerIsReportedQuickly(String setting) {
        ReportDbProperties p = new ReportDbProperties();
        p.setEnabled(true);
        p.setType(Type.valueOf(setting.split(" ")[0]));
        p.setUrl(setting.split(" ")[1]);
        p.setUsername("reader");
        p.setPassword("x");
        p.setConnectTimeout(Duration.ofSeconds(1));
        ReportDatabase database = new ReportDatabase(p);
        try {
            long start = System.nanoTime();
            assertThatThrownBy(database::describe).isInstanceOfSatisfying(ReportUnavailableException.class,
                    ex -> assertThat(ex.getReason()).isEqualTo(ReportUnavailableException.Reason.UNREACHABLE));
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(10));
        } finally {
            database.close();
        }
    }

    private static ReportParameter parameter(String name, ReportParameter.Type type) {
        return new ReportParameter(name, name, type, true, List.of(), "");
    }

    private static ReportValues read(List<ReportParameter> parameters, Map<String, String> values) {
        return ReportValues.read(parameters, values, null);
    }
}
