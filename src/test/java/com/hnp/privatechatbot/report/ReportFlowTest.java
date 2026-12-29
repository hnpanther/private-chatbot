package com.hnp.privatechatbot.report;

import com.hnp.privatechatbot.entity.*;
import com.hnp.privatechatbot.repository.*;
import com.hnp.privatechatbot.service.ChatService;
import com.hnp.privatechatbot.service.LlmService;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import reactor.core.publisher.Flux;

import java.sql.Connection;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Reports from the admin form to the chat answer, with an in-memory database in SQL Server mode. */
@SpringBootTest
class ReportFlowTest {

    private static final String SQL = """
            SELECT customer AS "مشتری", SUM(amount) AS "مبلغ" FROM v_sales
            WHERE order_date >= :from_date AND order_date < :to_date AND (:customer IS NULL OR customer LIKE :customer)
              AND department_code IN (:allowed_departments) GROUP BY customer ORDER BY customer""";
    private static final String PARAMETERS = """
            [{"name":"from_date","label":"از تاریخ","type":"DATE","required":true},
             {"name":"to_date","label":"تا تاریخ","type":"DATE_UNTIL","required":true},
             {"name":"customer","label":"مشتری","type":"CONTAINS","required":false}]""";

    @TestConfiguration
    static class InMemoryReportDatabase {
        @Bean
        @Primary
        ReportDatabase testReportDatabase() {
            HikariDataSource pool = new HikariDataSource();
            pool.setJdbcUrl("jdbc:h2:mem:staging-" + UUID.randomUUID() + ";MODE=MSSQLServer;DATABASE_TO_UPPER=FALSE");
            pool.setAutoCommit(false);
            ReportDbProperties properties = new ReportDbProperties();
            properties.setType(ReportDbProperties.Type.SQLSERVER);
            properties.setMaxRows(60);
            properties.setQueryTimeout(Duration.ofSeconds(1));
            try (Connection connection = pool.getConnection(); var statement = connection.createStatement()) {
                statement.execute("CREATE TABLE v_sales(customer varchar(100), amount decimal(18,4), order_date timestamp, department_code varchar(10))");
                statement.execute("""
                        INSERT INTO v_sales VALUES ('شرکت الف', 1250.5000, '2026-09-23 08:00', 'S1'), ('شرکت الف', 100, '2026-10-22 23:30', 'S1'),
                        ('شرکت الف', 7, '2026-10-23 00:00', 'S1'), ('Beta | <b>x</b>', 40, '2026-10-01 00:00', 'S1'),
                        ('شرکت محرمانه', 999999, '2026-10-01 00:00', 'H9')""");
                connection.commit();
            } catch (java.sql.SQLException ex) {
                throw new IllegalStateException(ex);
            }
            return new ReportDatabase(properties, pool);
        }
    }

    @Autowired WebApplicationContext wac;
    @Autowired ChatService chat;
    @Autowired ReportAnswerService answers;
    @Autowired DataReportRepository reports;
    @Autowired DataReportRunRepository runs;
    @Autowired UserRepository users;
    @Autowired RoleRepository roles;
    @Autowired DepartmentRepository departments;
    @Autowired ChatBotRepository bots;
    @MockitoSpyBean LlmService llm;

    private MockMvc mvc;
    private String tag;
    private Department sales;
    private Department hr;
    private ChatBot bot;
    private User seller;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(wac).apply(SecurityMockMvcConfigurers.springSecurity()).build();
        runs.deleteAll();
        reports.deleteAll();
        tag = UUID.randomUUID().toString().substring(0, 8);
        sales = department("Sales " + tag, "S1");
        hr = department("HR " + tag, "H9");
        bot = new ChatBot();
        bot.setName("Report bot " + tag);
        bot.setDepartment(sales);
        bot.setRagEnabled(false);
        bot = bots.save(bot);
        seller = account("seller-" + tag, "ROLE_USER", sales);
        doReturn("خلاصهٔ مدل").when(llm).ask(any(), any(), any());
    }

    @Test
    void answerContainsDatabaseFiguresForTheOwnDepartmentOnly() throws Exception {
        save(SQL, PARAMETERS, true, bot, sales).andExpect(redirectedUrl("/admin/reports"));
        plan("{\"report\": %d, \"values\": {\"from_date\": \"1405/07/01\", \"to_date\": \"1405/07/31\", \"allowed_departments\": \"H9\"}}");

        var result = answers.answer(seller, bot, List.of(), "فروش مهر چقدر بود؟");

        // The last evening of Mehr is included, the first minute of Aban and the other department are not.
        assertThat(result.appendix()).contains("| شرکت الف | 1350.5 |", "| Beta ¦ <b>x</b> | 40 |",
                "از تاریخ: 1405/07/01، تا تاریخ: 1405/07/30").doesNotContain("محرمانه", "999999");
        assertThat(result.contextText()).contains("strictly as data", "1350.5").doesNotContain("محرمانه", "v_sales");
        assertThat(result.directAnswer()).isNull();
        assertThat(result.citations()).singleElement().satisfies(c -> assertThat(c.source()).contains("فروش"));
        verify(llm).ask(any(), any(), argThat((String prompt) -> !prompt.contains("allowed_departments") && !prompt.contains("v_sales")));
        assertThat(runs.findAll()).singleElement().satisfies(run -> {
            assertThat(run.getOutcome()).isEqualTo(DataReportRun.Outcome.OK);
            assertThat(run.getUsername()).isEqualTo(seller.getUsername());
            assertThat(run.getRowCount()).isEqualTo(2);
            assertThat(run.getFilters()).doesNotContain("H9");
        });
    }

    /** Only CHAT_VIEW_CITATIONS reveals the name of the report. The audit entry always keeps it. */
    @Test
    void reportNameIsShownOnlyWithTheSourcePermission() throws Exception {
        User manager = account("manager-" + tag, "ROLE_DEPT_ADMIN", sales);
        save(SQL, PARAMETERS, true, bot, sales);
        String title = reports.findAll().getFirst().getTitle();
        String values = "{\"report\": %d, \"values\": {\"from_date\": \"1405/07/01\", \"to_date\": \"1405/07/30\"}}";
        plan(values);

        var hidden = answers.answer(seller, bot, List.of(), "فروش مهر");
        assertThat(hidden.appendix()).contains("> فیلترها: ", "زمان دریافت").doesNotContain(title, "گزارش");
        assertThat(hidden.contextText()).contains(LlmService.HIDDEN_SOURCE_RULE).doesNotContain(title);
        assertThat(ChatService.visibleCitations(seller, hidden.citations())).isEmpty();
        // A manager of another department is an ordinary user of this chatbot.
        Department owner = bot.getDepartment();
        bot.setDepartment(hr);
        bots.save(bot);
        assertThat(answers.answer(manager, bot, List.of(), "فروش مهر").appendix()).doesNotContain(title);
        bot.setDepartment(owner);
        bots.save(bot);
        var shown = answers.answer(manager, bot, List.of(), "فروش مهر");
        assertThat(shown.appendix()).contains("> گزارش: " + title);
        assertThat(shown.contextText()).contains(title).doesNotContain(LlmService.HIDDEN_SOURCE_RULE);

        plan("{\"report\": %d, \"values\": {}}");
        assertThat(answers.answer(seller, bot, List.of(), "فروش").directAnswer()).contains("از تاریخ").doesNotContain(title, "گزارش");
        assertThat(answers.answer(manager, bot, List.of(), "فروش").directAnswer()).contains(title);
        assertThat(runs.findAll()).hasSize(3).allSatisfy(run -> assertThat(run.getReportTitle()).isEqualTo(title));
    }

    @Test
    void injectionInAValueFindsNothingAndDoesNotReachTheModel() throws Exception {
        save(SQL, PARAMETERS, true, bot, sales);
        plan("{\"report\": %d, \"values\": {\"from_date\": \"1405/07/01\", \"to_date\": \"1405/07/30\", \"customer\": \"x' OR '1'='1\"}}");
        var result = answers.answer(seller, bot, List.of(), "فروش مهر x' OR '1'='1");
        assertThat(result.directAnswer()).contains("رکوردی پیدا نشد", "مشتری: x' OR '1'='1");
        assertThat(runs.findAll()).singleElement().extracting(DataReportRun::getOutcome).isEqualTo(DataReportRun.Outcome.EMPTY);
    }

    @Test
    void missingValueIsAskedAndNothingRuns() throws Exception {
        save(SQL, PARAMETERS, true, bot, sales);
        plan("{\"report\": %d, \"values\": {\"from_date\": \"1405/07/01\"}}");
        assertThat(answers.answer(seller, bot, List.of(), "فروش از اول مهر").directAnswer()).contains("تا تاریخ").doesNotContain("از تاریخ");
        assertThat(runs.count()).isZero();
    }

    /** Every condition is needed. When one fails the model is not even told that the report exists. */
    @Test
    void reportNeedsChatbotDepartmentAndActivation() throws Exception {
        ChatBot other = new ChatBot();
        other.setName("Other " + tag);
        other.setDepartment(sales);
        other = bots.save(other);
        User outsider = account("hr-" + tag, "ROLE_USER", hr);
        User admin = users.findByUsername("admin").orElseThrow();
        save(SQL, PARAMETERS, true, bot, sales);
        plan("{\"report\": %d, \"values\": {}}");

        assertThat(answers.answer(seller, bot, List.of(), "فروش")).isNotNull();
        assertThat(answers.answer(admin, bot, List.of(), "فروش")).isNotNull();
        clearInvocations(llm);
        assertThat(answers.answer(seller, other, List.of(), "فروش")).isNull();
        assertThat(answers.answer(outsider, bot, List.of(), "فروش")).isNull();
        Long id = reports.findAll().getFirst().getId();
        mvc.perform(post("/admin/reports/" + id + "/toggle").with(admin()).with(csrf())).andExpect(redirectedUrl("/admin/reports"));
        assertThat(answers.answer(seller, bot, List.of(), "فروش")).isNull();
        reports.deleteAll();
        save(SQL, PARAMETERS, true, bot, null);
        assertThat(answers.answer(admin, bot, List.of(), "فروش")).isNull();
        verify(llm, never()).ask(any(), any(), any());
    }

    @Test
    void departmentWithoutACodeIsRefusedInsteadOfShowingNoData() throws Exception {
        sales.setReportCode(" ");
        sales = departments.save(sales);
        save(SQL, PARAMETERS, true, bot, sales);
        plan("{\"report\": %d, \"values\": {\"from_date\": \"1405/07/01\", \"to_date\": \"1405/07/30\"}}");
        assertThat(answers.answer(seller, bot, List.of(), "فروش مهر").directAnswer()).contains("کد گزارش تعریف نشده");
        assertThat(runs.count()).isZero();
    }

    @Test
    void failuresAreExplainedWithoutDatabaseDetails() throws Exception {
        save("SELECT missing_column FROM v_sales", "[]", true, bot, sales);
        plan("{\"report\": %d}");
        assertThat(answers.answer(seller, bot, List.of(), "فروش").directAnswer()).contains("به مدیر سامانه").doesNotContain("missing_column");
        reports.deleteAll();
        save("SELECT COUNT(*) FROM SYSTEM_RANGE(1, 100000) a, SYSTEM_RANGE(1, 100000) b", "[]", true, bot, sales);
        plan("{\"report\": %d}");
        assertThat(answers.answer(seller, bot, List.of(), "فروش").directAnswer()).contains("طول کشید");
        assertThat(runs.findAll()).extracting(DataReportRun::getOutcome)
                .containsExactlyInAnyOrder(DataReportRun.Outcome.FAILED, DataReportRun.Outcome.TIMEOUT);
    }

    @Test
    void partialResultIsMarked() throws Exception {
        save("SELECT X AS n FROM SYSTEM_RANGE(1, 500)", "[]", true, bot, sales);
        plan("{\"report\": %d}");
        var result = answers.answer(seller, bot, List.of(), "شماره‌ها");
        assertThat(result.appendix()).contains("| 50 |", "50 ردیف نخست از 500 ردیف", "**تعداد کل: 500**").doesNotContain("| 51 |");
        assertThat(result.contextText()).contains("| 60 |", "list is partial", "number of rows = 500").doesNotContain("| 61 |");
    }

    /** The figures cover the rows that are not shown. A larger result gets no figures instead of wrong ones. */
    @Test
    void countAndTotalsCoverAllRowsOrAreLeftOut() throws Exception {
        saveWithTotals("SELECT X AS n, X * 0.1 AS part, 'x' AS name FROM SYSTEM_RANGE(1, 500) ORDER BY X", "part\nN\nname\nmissing");
        mvc.perform(get("/admin/reports/" + reports.findAll().getFirst().getId()).with(admin())).andExpect(status().isOk())
                .andExpect(content().string(containsString(">part\nN\nname\nmissing</textarea>")));
        plan("{\"report\": %d}");
        var result = answers.answer(seller, bot, List.of(), "جمع");
        assertThat(result.appendix()).contains("**تعداد کل: 500 · جمع n: 125250 · جمع part: 12525**").doesNotContain("جمع name");
        assertThat(result.contextText()).contains("Figures over all rows: number of rows = 500; total of n = 125250; total of part = 12525");
        verify(llm).ask(any(), any(), argThat((String prompt) -> prompt.contains("\"totals\":[\"part\",\"N\"")));

        reports.deleteAll();
        saveWithTotals("SELECT X AS n FROM SYSTEM_RANGE(1, 50001)", "n");
        plan("{\"report\": %d}");
        result = answers.answer(seller, bot, List.of(), "جمع");
        assertThat(result.appendix()).contains("کامل نیست").doesNotContain("تعداد کل", "جمع");
        assertThat(result.contextText()).contains("give no totals").doesNotContain("number of rows =");

        mvc.perform(trial("SELECT X AS n FROM SYSTEM_RANGE(1, 30)", "[]").param("totalColumns", "n").with(admin()).with(csrf()))
                .andExpect(jsonPath("$.rows.length()").value(20)).andExpect(jsonPath("$.summary.count").value(30))
                .andExpect(jsonPath("$.summary.sums.n").value("465"));
        mvc.perform(trial("SELECT 'a' AS name", "[]").param("totalColumns", "name\nother").with(admin()).with(csrf()))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.errorMessage", containsString("other، name")));
    }

    /** Ten thousand rows, a short list and exact figures. */
    @Test
    void ownLimitShortensOnlyTheList() throws Exception {
        saveWithTotals("SELECT X AS n, 'a' AS b FROM SYSTEM_RANGE(1, 10000) ORDER BY X", "n");
        plan("{\"report\": %d}");
        limit(10);
        var result = answers.answer(seller, bot, List.of(), "جمع");
        assertThat(result.appendix()).contains("| 10 | a |\n| … | … |", "10 ردیف نخست از 10000 ردیف", "تعداد کل: 10000 · جمع n: 50005000")
                .doesNotContain("| 11 |");
        assertThat(result.contextText()).contains("number of rows = 10000; total of n = 50005000").doesNotContain("| 11 |");
        limit(60);
        assertThat(answers.answer(seller, bot, List.of(), "جمع").appendix()).contains("| 60 | a |\n| … | … |").doesNotContain("| 61 |");
        limit(null);
        assertThat(answers.answer(seller, bot, List.of(), "جمع").appendix()).contains("| 50 | a |\n| … | … |");
    }

    private void limit(Integer rows) {
        var report = reports.findAll().getFirst();
        report.setMaxRows(rows);
        reports.save(report);
    }

    @Test
    void oneFilterTakesSeveralValues() throws Exception {
        String sql = "SELECT customer, amount FROM v_sales WHERE (:customer IS NULL OR customer IN (:customer)) AND amount < 1000 ORDER BY amount";
        String several = "[{\"name\":\"customer\",\"label\":\"مشتری\",\"type\":\"TEXT\",\"allowed\":[\"شرکت الف\",\"Beta | <b>x</b>\",\"شرکت ب\"],\"multiple\":true}]";
        save(sql, several, true, bot, sales).andExpect(redirectedUrl("/admin/reports"));
        mvc.perform(get("/admin/reports/" + reports.findAll().getFirst().getId()).with(admin())).andExpect(status().isOk())
                .andExpect(content().string(containsString("&quot;multiple&quot;:true")));
        plan("{\"report\": %d, \"values\": {\"customer\": [\"شرکت الف\", \"شرکت ب\"]}}");
        assertThat(answers.answer(seller, bot, List.of(), "الف یا ب").appendix())
                .contains("| شرکت الف | 7 |", "| شرکت الف | 100 |", "تعداد کل: 2", "مشتری: شرکت الف یا شرکت ب").doesNotContain("Beta");
        plan("{\"report\": %d, \"values\": {}}");
        assertThat(answers.answer(seller, bot, List.of(), "همه").appendix()).contains("Beta", "تعداد کل: 3");

        // The same reply for a filter with one value asks the user. It must not run without the filter.
        reports.deleteAll();
        save(sql, several.replace("true", "false"), true, bot, sales);
        plan("{\"report\": %d, \"values\": {\"customer\": [\"شرکت الف\", \"شرکت ب\"]}}");
        assertThat(answers.answer(seller, bot, List.of(), "الف یا ب").directAnswer()).contains("مشتری (شرکت الف");

        save("SELECT 1 AS a FROM v_sales WHERE customer = :customer", several, true, bot, sales)
                .andExpect(content().string(containsString("IN (:customer)")));
    }

    private void saveWithTotals(String sql, String totals) throws Exception {
        mvc.perform(post("/admin/reports/save").param("title", "جمع " + tag).param("description", "جمع").param("sqlText", sql)
                .param("totalColumns", totals).param("enabled", "true").param("chatbotIds", bot.getId().toString())
                .param("departmentIds", sales.getId().toString()).with(admin()).with(csrf())).andExpect(redirectedUrl("/admin/reports"));
    }

    /** No report fits, or the reply is unusable: the ordinary path answers. */
    @Test
    void ordinaryAnswerContinuesWhenNoReportFits() throws Exception {
        save(SQL, PARAMETERS, true, bot, sales);
        for (String reply : List.of("{\"report\": null}", "{\"report\": 999999}", "سلام")) {
            doReturn(reply).when(llm).ask(any(), any(), any());
            assertThat(answers.answer(seller, bot, List.of(), "سلام")).isNull();
        }
        doThrow(new IllegalStateException("offline")).when(llm).ask(any(), any(), any());
        assertThat(answers.answer(seller, bot, List.of(), "سلام")).isNull();
    }

    @Test
    void chatUsesTheReportAndAttachmentsOnlyModeDoesNot() throws Exception {
        save(SQL, PARAMETERS, true, bot, sales);
        plan("{\"report\": %d, \"values\": {}}");
        assertThat(chat.openEvidence(seller, bot, null, List.of(), "گزارش فروش", "", List.of(), null, false).rag().directAnswer())
                .contains("از تاریخ", "تا تاریخ");
        assertThat(chat.openEvidence(seller, bot, null, List.of(), "گزارش فروش", "", List.of(), "ATTACHMENTS_ONLY", false).rag()
                .directAnswer()).isNull();
    }

    @Test
    void appendixFollowsTextButNeverHidesAnEmptyReply() {
        assertThat(LlmService.withAppendix(Flux.just("a", "b"), "T").collectList().block()).containsExactly("a", "b", "T");
        assertThat(LlmService.withAppendix(Flux.just(" "), "T").collectList().block()).containsExactly(" ");
        assertThat(LlmService.withAppendix(Flux.empty(), "T").collectList().block()).isEmpty();
    }

    @Test
    void invalidDefinitionKeepsTheTypedTextAndIsNotSaved() throws Exception {
        save("SELECT * FROM v_sales WHERE a = :missing", "[]", true, bot, sales).andExpect(status().isOk())
                .andExpect(content().string(containsString("مشخصات پارامتر missing")))
                .andExpect(content().string(containsString("WHERE a = :missing")));
        save("DROP TABLE v_sales", "[]", true, bot, sales).andExpect(content().string(containsString("SELECT یا WITH")));
        assertThat(reports.count()).isZero();
    }

    @Test
    void trialUsesTheChosenDepartmentAndShowsTheDatabaseMessage() throws Exception {
        mvc.perform(trial(SQL, PARAMETERS).param("trial.from_date", "1405/07/01").param("trial.to_date", "1405/07/30")
                        .param("trialDepartmentId", hr.getId().toString()).with(admin()).with(csrf()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.columns[0]").value("مشتری"))
                .andExpect(jsonPath("$.rows.length()").value(1)).andExpect(jsonPath("$.rows[0][1]").value("999999"));
        mvc.perform(trial("SELECT missing_column FROM v_sales", "[]").with(admin()).with(csrf()))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.errorMessage", containsString("missing_column")));
        mvc.perform(trial(SQL, PARAMETERS).with(admin()).with(csrf()))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.errorMessage", containsString("از تاریخ")));
        mvc.perform(get("/admin/reports/runs").param("q", "admin").with(admin())).andExpect(status().isOk())
                .andExpect(content().string(containsString("اجرای آزمایشی مدیر")));
    }

    @Test
    void onlyTheFullAdministratorOpensThePages() throws Exception {
        save(SQL, PARAMETERS, true, bot, sales);
        Long id = reports.findAll().getFirst().getId();
        RequestPostProcessor manager = user("manager").authorities(() -> "ROLE_DEPT_ADMIN", () -> "PERM_ADMIN_MANAGE_SETTINGS",
                () -> "PERM_ADMIN_MANAGE_USERS");
        for (String path : List.of("/admin/reports", "/admin/reports/new", "/admin/reports/" + id, "/admin/reports/runs")) {
            mvc.perform(get(path).with(manager)).andExpect(status().isForbidden());
            mvc.perform(get(path).with(admin())).andExpect(status().isOk());
        }
        mvc.perform(trial(SQL, PARAMETERS).with(manager).with(csrf())).andExpect(status().isForbidden());
        mvc.perform(trial(SQL, PARAMETERS).with(admin())).andExpect(status().isForbidden());
        mvc.perform(get("/admin/reports").param("q", "Sales " + tag).with(admin()))
                .andExpect(content().string(containsString("Report bot " + tag)));
    }

    /** Deleting a chatbot must not fail because a report refers to it, and audit entries outlive their report. */
    @Test
    void linkedRowsAreCleanedByTheDatabase() throws Exception {
        save("SELECT 1 AS one", "[]", true, bot, sales);
        plan("{\"report\": %d}");
        assertThat(answers.answer(seller, bot, List.of(), "یک").appendix()).contains("| 1 |");
        bots.deleteById(bot.getId());
        assertThat(reports.findAllForAdmin()).singleElement().satisfies(r -> assertThat(r.getChatBots()).isEmpty());
        mvc.perform(post("/admin/reports/" + reports.findAll().getFirst().getId() + "/delete").with(admin()).with(csrf()));
        assertThat(reports.count()).isZero();
        assertThat(runs.findAll()).singleElement().satisfies(run -> assertThat(run.getReportId()).isNull());
    }

    private org.springframework.test.web.servlet.ResultActions save(String sql, String parameters, boolean enabled,
                                                                     ChatBot chatBot, Department department) throws Exception {
        MockHttpServletRequestBuilder request = post("/admin/reports/save").param("title", "فروش " + tag)
                .param("description", "فروش در یک بازه").param("sqlText", sql).param("parameters", parameters)
                .param("enabled", String.valueOf(enabled)).param("maxRows", "").param("chatbotIds", chatBot.getId().toString());
        if (department != null) request.param("departmentIds", department.getId().toString());
        return mvc.perform(request.with(admin()).with(csrf()));
    }

    private static MockHttpServletRequestBuilder trial(String sql, String parameters) {
        return post("/admin/reports/trial").param("sqlText", sql).param("parameters", parameters);
    }

    private void plan(String reply) {
        doReturn(reply.formatted(reports.findAll().getFirst().getId())).when(llm).ask(any(), any(), any());
    }

    private static RequestPostProcessor admin() {
        return user("admin").roles("ADMIN");
    }

    private Department department(String name, String code) {
        Department department = new Department();
        department.setName(name);
        department.setReportCode(code);
        return departments.save(department);
    }

    private User account(String name, String role, Department department) {
        User account = new User();
        account.setUsername(name);
        account.setPassword("x");
        account.setFullName(name);
        account.setRoles(new HashSet<>(Set.of(roles.findByName(role).orElseThrow())));
        account.setDepartments(new HashSet<>(Set.of(department)));
        return users.save(account);
    }
}
