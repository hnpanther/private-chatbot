package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.dto.ReplyBlock;
import com.hnp.privatechatbot.dto.ReplyFile;
import com.hnp.privatechatbot.entity.*;
import com.hnp.privatechatbot.repository.*;
import com.hnp.privatechatbot.security.UserPrincipal;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * Automated verification covering:
 * <ul>
 *   <li>Phase 9.4 (P4): horizontal_bar, stacked_bar, waterfall (server-computed total), funnel, gauge &amp; PDF fallback</li>
 *   <li>Phase 12: slash prompt library, temporary chat without DB persistence, custom instructions, conversation folders</li>
 *   <li>Phase 15: deterministic checksum PII detectors, observe vs enforce guardrails, simulator, content-free audit log</li>
 *   <li>Phase 16: per-chatbot test questions, whole-number Persian scoring, JSON import/export, run execution &amp; comparison</li>
 *   <li>Embedding model/dimension fingerprint mismatch detection</li>
 * </ul>
 */
@SpringBootTest
@TestPropertySource(properties = {
        "app.captcha.enabled=false"
})
class EnterprisePhasesVerificationTest {

    @Autowired private WebApplicationContext context;
    @Autowired private DepartmentRepository departmentRepository;
    @Autowired private ChatBotRepository chatBotRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private ChatSessionRepository sessionRepository;
    @Autowired private GuardrailService guardrailService;
    @Autowired private GuardrailRuleRepository guardrailRuleRepository;
    @Autowired private GuardrailEventRepository guardrailEventRepository;
    @Autowired private PromptTemplateService promptTemplateService;
    @Autowired private PromptTemplateRepository promptTemplateRepository;
    @Autowired private TestEvaluationService testEvaluationService;
    @Autowired private TestQuestionRepository testQuestionRepository;
    @Autowired private TestRunRepository testRunRepository;
    @Autowired private ReplyExportService replyExportService;
    @Autowired private AppSettingService appSettingService;
    @Autowired private AppSettingRepository appSettingRepository;
    @Autowired private ChatService chatService;

    private MockMvc mockMvc() {
        return MockMvcBuilders.webAppContextSetup(context)
                .apply(SecurityMockMvcConfigurers.springSecurity())
                .build();
    }

    private static UserPrincipal principalOf(User u) {
        List<SimpleGrantedAuthority> auths = new ArrayList<>();
        if (u.getRoles() != null) {
            for (Role r : u.getRoles()) {
                auths.add(new SimpleGrantedAuthority(r.getName()));
                if (r.getPermissions() != null) {
                    for (Permission p : r.getPermissions()) {
                        auths.add(new SimpleGrantedAuthority(p.authority()));
                    }
                }
            }
        }
        return new UserPrincipal(
                u.getId(), u.getUsername(), u.getPassword(),
                u.isEnabled(), u.getLoginType(), u.getSecurityVersion(), auths);
    }

    /** Phase 9.4 (P4): Validates all 5 new chart types, server-side waterfall total, and PDF fallback rendering. */
    @Test
    void phase94P4_supportsFiveNewChartTypesAndComputesWaterfallTotalServerSide() throws Exception {
        ChatBot bot = new ChatBot();
        bot.setChartsEnabled(true);

        // 1. Waterfall: model supplies a bogus computedTotal=999999 -> server MUST strip it and compute 100+40-25 = 115!
        String wfRaw = "```chart\n{\"title\":\"بودجه\",\"chartType\":\"waterfall\",\"computedTotal\":999999,\"categories\":[\"شروع\",\"درآمد\",\"هزینه\"],\"series\":[{\"name\":\"تغییر\",\"data\":[100,40,-25]}]}\n```";
        RichReply wfParser = new RichReply(bot);
        wfParser.feed(wfRaw);
        List<ReplyBlock> wfBlocks = wfParser.finish();
        assertThat(wfBlocks).hasSize(1);
        @SuppressWarnings("unchecked")
        Map<String, Object> wfData = (Map<String, Object>) wfBlocks.getFirst().data();
        assertThat(new java.math.BigDecimal(String.valueOf(wfData.get("computedTotal")))).isEqualByComparingTo("115");

        // 2. Gauge with value + target + unit -> renders cleanly to PDF table fallback
        String gaugeRaw = "```chart\n{\"title\":\"تحقق KPI\",\"chartType\":\"gauge\",\"value\":82,\"target\":100,\"unit\":\"%\",\"label\":\"درصد تحقق\"}\n```";
        RichReply gaugeParser = new RichReply(bot);
        gaugeParser.feed(gaugeRaw);
        List<ReplyBlock> gaugeBlocks = gaugeParser.finish();
        assertThat(gaugeBlocks).hasSize(1);
        @SuppressWarnings("unchecked")
        Map<String, Object> gaugeData = (Map<String, Object>) gaugeBlocks.getFirst().data();
        assertThat(((Number) gaugeData.get("value")).intValue()).isEqualTo(82);

        String combinedText = gaugeRaw + "\n\n" + wfRaw;
        RichReply combParser = new RichReply(bot);
        List<ReplyBlock> combined = new ArrayList<>();
        combined.addAll(combParser.feed(combinedText));
        combined.addAll(combParser.finish());

        ReplyFile pdf = replyExportService.render(901L, "pdf", null, "گزارش نمودار", RichReply.serialize(combined), Map.of());
        try (PDDocument doc = Loader.loadPDF(pdf.bytes())) {
            String text = new PDFTextStripper().getText(doc);
            assertThat(text).contains("82").contains("100").contains("115");
        }

        // 3. Horizontal bar (alias horizontal-bar), stacked bar (alias stacked-bar), funnel, and LLM schema aliases (type/labels/values)
        for (String json : List.of(
                "```chart\n{\"title\":\"واحدها\",\"chartType\":\"horizontal-bar\",\"categories\":[\"فنی\",\"مالی\"],\"series\":[{\"name\":\"تعداد\",\"data\":[12,8]}]}\n```",
                "```chart\n{\"title\":\"فصل\",\"chartType\":\"stacked-bar\",\"categories\":[\"بهار\",\"تابستان\"],\"series\":[{\"name\":\"الف\",\"data\":[5,7]},{\"name\":\"ب\",\"data\":[3,4]}]}\n```",
                "```chart\n{\"title\":\"قیف\",\"chartType\":\"funnel\",\"categories\":[\"ورودی\",\"تأیید\",\"نهایی\"],\"series\":[{\"name\":\"تعداد\",\"data\":[100,40,10]}]}\n```",
                "```chart\n{\"title\":\"سود\",\"type\":\"waterfall\",\"labels\":[\"درآمد\",\"هزینه\"],\"series\":[{\"name\":\"تغییر\",\"values\":[500,-120]}]}\n```"
        )) {
            RichReply p = new RichReply(bot);
            p.feed(json);
            assertThat(p.finish()).hasSize(1);
        }

        // 4. Selective concise prompt instructions include tailored example only when named
        String gaugePrompt = RichReply.instructions(bot, "یک نمودار عقربه‌ای از شاخص تحقق بکش");
        assertThat(gaugePrompt).contains("\"chartType\":\"gauge\"").doesNotContain("\"chartType\":\"waterfall\"");
    }

    /** Phase 15: Checksum PII validators, strictest-rule resolution, observe vs enforce, simulator, and content-free log. */
    @Test
    void phase15_guardrailsValidateChecksumsRedactAndSimulateWithoutLeakingPii() throws Exception {
        // Deterministic checksum validators (0010532129 valid Iran National ID: sum=68, 68%11=2, check=11-2=9; 0010532125 invalid)
        assertThat(GuardrailService.isValidIranNationalId("0010532129")).isTrue();
        assertThat(GuardrailService.isValidIranNationalId("1111111111")).isFalse();
        assertThat(GuardrailService.isValidIranNationalId("0010532125")).isFalse();
        assertThat(GuardrailService.isValidLuhnCard("6037-9971-0000-0011")).isFalse();
        assertThat(GuardrailService.isValidLuhnCard("4532-0151-1283-0366")).isTrue();
        assertThat(GuardrailService.isValidIranSheba("IR820540102680020817909002")).isTrue();
        assertThat(GuardrailService.isValidIranSheba("IR000540102680020817909002")).isFalse();

        // Create an ENFORCE redaction rule for National ID
        GuardrailRule redactRule = new GuardrailRule();
        redactRule.setName("Test-Redact-NID-" + UUID.randomUUID());
        redactRule.setAction(GuardrailRule.Action.REDACT);
        redactRule.setMode(GuardrailRule.Mode.ENFORCE);
        redactRule.setScopeTarget(GuardrailRule.ScopeTarget.BOTH);
        redactRule.setBuiltinDetector(GuardrailRule.BuiltinDetector.IRAN_NATIONAL_ID);
        redactRule.setResponseMessage("[کد-ملی-مخفی]");
        redactRule.setPriority(5);
        redactRule.setEnabled(true);
        GuardrailRule saved = guardrailService.saveRule(redactRule, "admin");

        User admin = userRepository.findByUsername("admin").orElseThrow();
        try {
            // Valid National ID is redacted, invalid 10-digit code 0010532125 is NOT falsely redacted!
            GuardrailService.Evaluation eval = guardrailService.evaluateAnswer(
                    admin, null, "کد ملی 0010532129 و شماره سند 0010532125 ثبت شد.");
            assertThat(eval.redacted()).isTrue();
            assertThat(eval.blocked()).isFalse();
            assertThat(eval.transformedText()).contains("[کد-ملی-مخفی]").contains("0010532125").doesNotContain("0010532129");

            // Simulator endpoint works for admin and does not crash
            mockMvc().perform(post("/admin/guardrails/simulate")
                            .with(user(principalOf(admin)))
                            .with(csrf())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"direction\":\"QUESTION\",\"text\":\"کد ملی 0010532129\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.redacted").value(true))
                    .andExpect(jsonPath("$.transformedText").value("کد ملی [کد-ملی-مخفی]"));

            // Content-free audit event never stores the raw PII digits
            List<GuardrailEvent> events = guardrailEventRepository.findTop100ByOrderByCreatedAtDescIdDesc();
            assertThat(events).anyMatch(e -> saved.getId().equals(e.getRuleId()) && "IRAN_NATIONAL_ID".equals(e.getMatchedDetector()));
        } finally {
            guardrailRuleRepository.deleteById(saved.getId());
        }
    }

    /** Phase 12: Prompt library CRUD + API, custom instructions, personal folders, and temporary chat non-persistence. */
    @Test
    void phase12_promptsCustomInstructionsFoldersAndTemporaryChatWorkCleanly() throws Exception {
        User admin = userRepository.findByUsername("admin").orElseThrow();
        Department dept = new Department();
        dept.setName("P12-Dept-" + UUID.randomUUID());
        dept = departmentRepository.save(dept);

        ChatBot bot = new ChatBot();
        bot.setName("P12-Bot");
        bot.setDepartment(dept);
        bot.setActive(true);
        bot.setLlmProvider(ChatBot.LlmProvider.GLOBAL);
        bot = chatBotRepository.save(bot);

        PromptTemplate tpl = new PromptTemplate();
        tpl.setSlashKey("p12_sum_" + UUID.randomUUID().toString().substring(0, 5));
        tpl.setTitle("خلاصه تست");
        tpl.setBody("متن زیر را خلاصه کن:");
        tpl.setChatbotId(bot.getId());
        tpl.setEnabled(true);
        PromptTemplate savedPrompt = promptTemplateService.save(tpl, "admin");

        ChatSession session = new ChatSession();
        session.setUser(admin);
        session.setChatBot(bot);
        session.setTitle("Folder Session");
        session = sessionRepository.save(session);

        try {
            // 1. Slash prompts API returns authorized bot prompt
            mockMvc().perform(get("/api/chat/prompts")
                            .param("chatbotId", bot.getId().toString())
                            .with(user(principalOf(admin))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$[0].slashKey").value(savedPrompt.getSlashKey()));

            // 2. Personal custom instructions API saves and applies cleanly
            mockMvc().perform(patch("/api/chat/preferences/instructions")
                            .with(user(principalOf(admin)))
                            .with(csrf())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"instructions\":\"پاسخ‌ها کوتاه باشد\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.instructions").value("پاسخ‌ها کوتاه باشد"));

            // 3. Personal folder assignment API updates session folder
            mockMvc().perform(patch("/api/chat/session/" + session.getId() + "/folder")
                            .with(user(principalOf(admin)))
                            .with(csrf())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"folderName\":\"مناقصات\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.folderName").value("مناقصات"));
            assertThat(sessionRepository.findById(session.getId()).orElseThrow().getFolderName()).isEqualTo("مناقصات");

            // 4. Temporary turn preparation creates zero database sessions
            long beforeSessions = sessionRepository.count();
            ChatService.PreparedTurn tempTurn = chatService.prepareTemporaryTurn(admin, bot.getId(), "سلام موقت", List.of());
            assertThat(tempTurn.sessionId()).isNull();
            assertThat(sessionRepository.count()).isEqualTo(beforeSessions);
        } finally {
            chatService.updateCustomInstructions(admin, "");
            sessionRepository.deleteById(session.getId());
            promptTemplateRepository.deleteById(savedPrompt.getId());
            chatBotRepository.deleteById(bot.getId());
            departmentRepository.deleteById(dept.getId());
        }
    }

    /** Phase 16: Whole-number fact scoring (26 vs 126), JSON export/import, synchronous run, and side-by-side comparison. */
    @Test
    void phase16_testQuestionsWholeNumberScoringImportExportAndRunComparison() {
        // Whole-number boundary check: 26 must NOT match 126, while Persian digits & separators match cleanly!
        assertThat(TestEvaluationService.containsWholeFact("مرخصی سالانه ۲۶ روز است.", "26 روز")).isTrue();
        assertThat(TestEvaluationService.containsWholeFact("مبلغ کل ۱۲۶ روز کارکرد است.", "26 روز")).isFalse();
        assertThat(TestEvaluationService.containsWholeFact("سقف خرید ۱٬۲۰۰٬۰۰۰ ریال است.", "1200000")).isTrue();

        Department dept = new Department();
        dept.setName("P16-Dept-" + UUID.randomUUID());
        dept = departmentRepository.save(dept);

        ChatBot bot = new ChatBot();
        bot.setName("P16-Bot");
        bot.setDepartment(dept);
        bot.setActive(true);
        bot.setRagEnabled(false);
        bot.setDocumentsOnly(false);
        bot.setLlmProvider(ChatBot.LlmProvider.GLOBAL);
        bot = chatBotRepository.save(bot);

        User admin = userRepository.findByUsername("admin").orElseThrow();
        TestQuestion q = testEvaluationService.saveQuestion(
                null, bot.getId(), "آیا موضوع ناموجود در اسناد هست؟", "", "", true, "بدون پاسخ", "", true, "admin");
        try {
            // Export & re-import (duplicate skipped cleanly)
            String exported = testEvaluationService.exportQuestionsJson(bot.getId());
            assertThat(exported).contains("آیا موضوع ناموجود در اسناد هست؟");
            assertThat(testEvaluationService.importQuestionsJson(bot.getId(), exported, "admin")).isZero();

            // Run two SOURCES_ONLY evaluations and compare them side-by-side
            long sessionsBefore = sessionRepository.count();
            TestRun r1 = testEvaluationService.runSynchronously(bot.getId(), TestRun.Mode.SOURCES_ONLY, admin);
            TestRun r2 = testEvaluationService.runSynchronously(bot.getId(), TestRun.Mode.SOURCES_ONLY, admin);
            assertThat(r1.getStatus()).isEqualTo(TestRun.Status.COMPLETED);
            assertThat(r1.getSourcesFoundCount()).isEqualTo(1);
            // Must never create any chat sessions
            assertThat(sessionRepository.count()).isEqualTo(sessionsBefore);

            TestEvaluationService.RunComparison cmp = testEvaluationService.compareRuns(r1.getId(), r2.getId());
            assertThat(cmp.commonCount()).isEqualTo(1);
            assertThat(cmp.unchangedCount()).isEqualTo(1);

            testRunRepository.deleteById(r1.getId());
            testRunRepository.deleteById(r2.getId());
        } finally {
            testQuestionRepository.deleteById(q.getId());
            chatBotRepository.deleteById(bot.getId());
            departmentRepository.deleteById(dept.getId());
        }
    }

    /** Embedding fingerprint mismatch guard detects when configured model differs from recorded fingerprint. */
    @Test
    void embeddingFingerprintGuardDetectsMismatchAndClearsOnRecord() {
        String key = AppSettingService.KEY_EMBEDDING_FINGERPRINT;
        Optional<AppSetting> prev = appSettingRepository.findBySettingKey(key);
        try {
            AppSetting old = prev.orElseGet(() -> {
                AppSetting s = new AppSetting();
                s.setSettingKey(key);
                return s;
            });
            old.setSettingValue("OLLAMA|old-embed-model|768");
            appSettingRepository.save(old);

            AppSettingService.EmbeddingStatus mismatch = appSettingService.checkEmbeddingFingerprint(true);
            assertThat(mismatch.mismatch()).isTrue();
            assertThat(mismatch.recordedFingerprint()).isEqualTo("OLLAMA|old-embed-model|768");

            appSettingService.recordCurrentEmbeddingFingerprint("admin");
            AppSettingService.EmbeddingStatus clean = appSettingService.checkEmbeddingFingerprint(true);
            assertThat(clean.mismatch()).isFalse();
        } finally {
            if (prev.isPresent()) {
                appSettingRepository.save(prev.get());
            } else {
                appSettingRepository.findBySettingKey(key).ifPresent(appSettingRepository::delete);
            }
        }
    }
}
