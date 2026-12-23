package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.dto.CatalogEntry;
import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.repository.RagTextRepository;
import com.hnp.privatechatbot.repository.ScopedVectorSearch;
import com.hnp.privatechatbot.service.tika.SmartTextChunker;
import com.hnp.privatechatbot.service.tika.SmartTextChunker.SourceUnit;
import com.hnp.privatechatbot.service.tika.SmartTextChunker.TextChunk;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementCreator;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests verifying Phase R1 improvements from {@code RAG_IMPROVEMENT_PLAN.md}:
 * <ul>
 *   <li>R1.1 — {@link ScopedVectorSearch} SQL scope pushdown preventing cross-bot semantic recall loss</li>
 *   <li>R1.2 — Structure-aware Persian clause &amp; IMS procedure chunking ({@link SmartTextChunker#chunkSections})</li>
 *   <li>R1.3 — Contextual chunk header injection &amp; citation snippet header stripping</li>
 *   <li>R1.4 — Same-section neighbor chunk expansion bounded by {@link PromptBudget}</li>
 *   <li>R1.5 — Strict inline citation, checklist, verbatim quote, and figure-isolation grounding instructions</li>
 * </ul>
 */
class RagPhaseR1ImprovementTest {

    // ── R1.1: Scoped Vector Search (Two Competing Chatbots) ───────────────────

    @Test
    @SuppressWarnings("unchecked")
    void r1_1_scopedVectorSearch_pushesChatbotScopeIntoSqlAndPreventsCrossBotRecallLoss() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        EmbeddingModel embeddingModel = mock(EmbeddingModel.class);
        when(embeddingModel.embed("مبلغ تضمین مناقصه")).thenReturn(new float[]{0.25f, -0.5f, 0.75f});

        Connection conn = mock(Connection.class);
        PreparedStatement ps = mock(PreparedStatement.class);
        when(conn.prepareStatement(anyString())).thenReturn(ps);

        ResultSet rs = mock(ResultSet.class);
        when(rs.next()).thenReturn(true, true, false);
        when(rs.getString("id")).thenReturn("c-1", "c-2");
        when(rs.getString("content")).thenReturn("مبلغ تضمین ۵۰۰ میلیون ریال", "ضمانت‌نامه بانکی معتبر");
        when(rs.getString("metadata")).thenReturn(
                "{\"document_id\":101,\"source\":\"tender-101.pdf\",\"page\":2,\"document_scope\":\"SCOPED\",\"assigned_chatbot_ids\":\"1\"}",
                "{\"document_id\":101,\"source\":\"tender-101.pdf\",\"page\":3,\"document_scope\":\"SCOPED\",\"assigned_chatbot_ids\":\"1\"}"
        );
        when(rs.getDouble("score")).thenReturn(0.84, 0.79);

        when(jdbc.query(any(PreparedStatementCreator.class), any(ResultSetExtractor.class))).thenAnswer(inv -> {
            PreparedStatementCreator psc = inv.getArgument(0);
            ResultSetExtractor<List<Document>> rse = inv.getArgument(1);
            psc.createPreparedStatement(conn);
            return rse.extractData(rs);
        });

        ScopedVectorSearch scopedSearch = new ScopedVectorSearch(jdbc, embeddingModel);

        ChatBot tenderBot = new ChatBot();
        tenderBot.setId(1L);
        tenderBot.setRagEnabled(true);

        LlmService llm = new LlmService(null, null);
        ReflectionTestUtils.setField(llm, "ragTopK", 2);
        ReflectionTestUtils.setField(llm, "ragSimilarityThreshold", 0.60);
        llm.setScopedVectorSearch(scopedSearch);

        LlmService.RagRetrievalResult res = llm.retrieveRag(tenderBot, List.of(), "مبلغ تضمین مناقصه");

        // TenderBot receives its full topK=2 scoped passages without IMS bot (id=2) crowding out hits
        assertThat(res.citations()).hasSize(2);
        assertThat(res.contextText()).contains("۵۰۰ میلیون ریال").contains("ضمانت‌نامه بانکی");

        // Verify SQL predicate bound botId="1" and topK=2 directly in PreparedStatement
        verify(ps).setString(2, "1");
        verify(ps).setString(3, "1");
        verify(ps).setDouble(7, 0.60);
        verify(ps).setInt(9, 2);
    }

    // ── R1.2: Structure-Aware Persian Clause & IMS Chunking ───────────────────

    @Test
    void r1_2_chunkSections_recognizesPersianClausesImsHeadingsMergesTinyAndSplitsOversized() {
        String page1 = """
                فصل اول: کلیات مناقصه

                ماده ۱ - موضوع پیمان
                خرید، نصب و راه‌اندازی تجهیزات ابزاردقیق خطوط تولید به شرح پیوست فنی و جدول مقادیر کارفرما می‌باشد.

                ماده ۲ - مبلغ تضمین شرکت در مناقصه
                بند ۲-۱- مبلغ تضمین شرکت در فرآیند مناقصه معادل ۵۰۰٬۰۰۰٬۰۰۰ ریال تعیین می‌گردد که باید به صورت ضمانت‌نامه بانکی بی‌قیدوشرط ارائه شود.
                """;
        String page2 = """
                تبصره ۱: ضمانت‌نامه‌های صادره از مؤسسات غیربانکی فاقد مجوز بانک مرکزی پذیرفته نخواهد شد و پاکت الف رد می‌گردد.
                """;

        List<TextChunk> tenderChunks = SmartTextChunker.chunkSections(
                List.of(new SourceUnit(1, "صفحه ۱", page1), new SourceUnit(2, "صفحه ۲", page2)),
                350, 600, 60);

        assertThat(tenderChunks).isNotEmpty();
        // Verify hierarchical section_path breadcrumbs were detected
        assertThat(tenderChunks.stream().map(TextChunk::sectionPath).toList())
                .anyMatch(p -> p.contains("فصل اول") && p.contains("ماده ۱"))
                .anyMatch(p -> p.contains("ماده ۲"));

        // IMS standard headings test + oversized section splitting
        String longProcedureBody = "گام اجرایی کنترل و ثبت مدارک سیستم مدیریت یکپارچه در واحد تضمین کیفیت. ".repeat(30);
        String imsDoc = """
                ۱- هدف
                تعیین ضوابط تهیه و کنترل مدارک.

                ۲- دامنه کاربرد
                کلیه واحدهای ستادی و عملیاتی سازمان.

                ۳- شرح روش اجرایی
                """ + longProcedureBody;

        List<TextChunk> imsChunks = SmartTextChunker.chunkSections(
                List.of(new SourceUnit(1, "صفحه ۱", imsDoc)),
                450, 700, 80);

        // Tiny sections ("هدف" and "دامنه کاربرد") merge cleanly, while oversized "شرح روش اجرایی" splits into multiple chunks keeping its sectionPath
        long procedureSlices = imsChunks.stream()
                .filter(c -> c.sectionPath().contains("شرح روش اجرایی"))
                .count();
        assertThat(procedureSlices).isGreaterThan(1);
    }

    // ── R1.3: Contextual Header Injection & Citation Snippet Stripping ────────

    @Test
    void r1_3_contextualChunkHeader_isPrependedForEmbeddingAndStrippedFromCitationSnippets() {
        CatalogEntry entry = new CatalogEntry(
                101L, "TE-1403-101.pdf", 6, "TENDER", "TE-1403-101", "1403101",
                "TE-1403-101", "خرید و نصب تجهیزات ابزاردقیق واحد فولادسازی", "02",
                "", "مناقصه TE-1403-101", "{}", 95, false, "صفحه ۱");

        String header = KnowledgeDocumentService.buildChunkContextHeader(
                entry, "TE-1403-101.pdf", "فصل ۲ › ماده ۵");

        assertThat(header)
                .isEqualTo("[مناقصه TE-1403-101 | خرید و نصب تجهیزات ابزاردقیق واحد فولادسازی | فصل ۲ › ماده ۵]");

        Document embeddedDoc = Document.builder()
                .id("chunk-5")
                .text(header + "\nمبلغ ۵۰۰٬۰۰۰٬۰۰۰ ریال به عنوان تضمین شرکت در مناقصه تعیین می‌گردد.")
                .metadata(Map.of(
                        "document_id", 101L,
                        "source", "TE-1403-101.pdf",
                        "page", 4,
                        "chunk_index", 5,
                        "context_header", header
                ))
                .score(0.91)
                .build();

        ScopedVectorSearch scopedSearch = mock(ScopedVectorSearch.class);
        when(scopedSearch.isAvailable()).thenReturn(true);
        when(scopedSearch.search(any(), anyString(), anySet(), anyDouble(), anyInt()))
                .thenReturn(List.of(embeddedDoc));

        ChatBot bot = new ChatBot();
        bot.setId(1L);
        bot.setRagEnabled(true);

        LlmService llm = new LlmService(null, null);
        llm.setScopedVectorSearch(scopedSearch);

        LlmService.RagRetrievalResult res = llm.retrieveRag(bot, List.of(), "مبلغ تضمین چقدر است؟");

        // LLM context keeps the full self-describing header, while user-facing citation snippet strips it cleanly
        assertThat(res.contextText()).contains(header).contains("۵۰۰٬۰۰۰٬۰۰۰ ریال");
        assertThat(res.citations()).hasSize(1);
        assertThat(res.citations().getFirst().snippet())
                .startsWith("مبلغ ۵۰۰٬۰۰۰٬۰۰۰ ریال")
                .doesNotContain("[مناقصه TE-1403-101");
    }

    // ── R1.4 & R1.5: Same-Section Neighbor Expansion + Grounding Prompt ───────

    @Test
    @SuppressWarnings("unchecked")
    void r1_4_and_r1_5_neighborExpansionAddsSameSectionAdjacentsAndInjectsStrictGroundingRules() {
        ChatClient chatClient = mock(ChatClient.class, Answers.RETURNS_DEEP_STUBS);
        RagTextRepository textRepo = mock(RagTextRepository.class);
        ScopedVectorSearch scopedSearch = mock(ScopedVectorSearch.class);
        when(scopedSearch.isAvailable()).thenReturn(true);

        Document hitChunk2 = Document.builder()
                .id("c-2")
                .text("۲. گواهی صلاحیت پیمانکاری معتبر از سازمان برنامه و بودجه.")
                .metadata(Map.of(
                        "document_id", 101L,
                        "source", "tender-101.pdf",
                        "chunk_index", 2,
                        "page", 3,
                        "section_path", "فصل ۳ › ماده ۷ - مدارک ارزیابی",
                        "document_scope", "SCOPED",
                        "assigned_chatbot_ids", "1"
                ))
                .score(0.88)
                .build();

        Document neighborPrevSameSection = Document.builder()
                .id("c-1")
                .text("۱. اصل ضمانت‌نامه بانکی شرکت در مناقصه در پاکت الف.")
                .metadata(Map.of(
                        "document_id", 101L,
                        "source", "tender-101.pdf",
                        "chunk_index", 1,
                        "page", 3,
                        "section_path", "فصل ۳ › ماده ۷ - مدارک ارزیابی",
                        "document_scope", "SCOPED",
                        "assigned_chatbot_ids", "1"
                ))
                .build();

        Document neighborNextDifferentSection = Document.builder()
                .id("c-3")
                .text("ماده ۸ - نحوه حل اختلاف و داوری قرارداد.")
                .metadata(Map.of(
                        "document_id", 101L,
                        "source", "tender-101.pdf",
                        "chunk_index", 3,
                        "page", 4,
                        "section_path", "فصل ۴ › ماده ۸ - حل اختلاف",
                        "document_scope", "SCOPED",
                        "assigned_chatbot_ids", "1"
                ))
                .build();

        when(scopedSearch.search(any(), anyString(), anySet(), anyDouble(), anyInt()))
                .thenReturn(List.of(hitChunk2));
        when(textRepo.search(nullable(String.class), anyList(), anyInt(), any())).thenReturn(List.of());
        when(textRepo.findChunksByIndices(eq(101L), anyCollection()))
                .thenReturn(List.of(neighborPrevSameSection, neighborNextDifferentSection));

        LlmService llm = new LlmService(chatClient, null);
        ReflectionTestUtils.setField(llm, "ragTopK", 3);
        ReflectionTestUtils.setField(llm, "ragNeighborWindow", 1);
        ReflectionTestUtils.setField(llm, "contextTokens", 64_000);
        llm.setTextRepository(textRepo);
        llm.setScopedVectorSearch(scopedSearch);

        ChatBot bot = new ChatBot();
        bot.setId(1L);
        bot.setLlmProvider(ChatBot.LlmProvider.GLOBAL);
        bot.setRagEnabled(true);

        LlmService.RagRetrievalResult rag = llm.retrieveRag(bot, List.of(), "مدارک لازم ارزیابی چیست؟");

        // c-1 (same section_path) is prepended before c-2; c-3 (different section_path) is excluded!
        assertThat(rag.contextText())
                .contains("۱. اصل ضمانت‌نامه بانکی")
                .contains("۲. گواهی صلاحیت پیمانکاری")
                .doesNotContain("ماده ۸ - نحوه حل اختلاف");
        assertThat(rag.contextText().indexOf("۱. اصل ضمانت‌نامه"))
                .isLessThan(rag.contextText().indexOf("۲. گواهی صلاحیت"));

        // Verify R1.5 strict grounding instructions in system prompt
        ArgumentCaptor<List<Message>> msgCaptor = ArgumentCaptor.forClass(List.class);
        when(chatClient.prompt().messages(msgCaptor.capture()).call().content()).thenReturn("پاسخ مستند");

        llm.chatWithRag(bot, List.of(), "مدارک لازم ارزیابی چیست؟", rag, false);

        String systemText = msgCaptor.getValue().getFirst().getText();
        assertThat(systemText)
                .contains("[source | location]")
                .contains("numbered checklist")
                .contains("Never combine figures, dates, or conditions from different documents")
                .contains("Quote amounts, currencies, dates, deadlines, and identifiers exactly");

        // A user without the source permission gets the same evidence, without a request for citations.
        llm.chatWithRag(bot, List.of(), "مدارک لازم ارزیابی چیست؟", rag.withoutSources(), false);
        assertThat(msgCaptor.getValue().getFirst().getText())
                .contains(LlmService.HIDDEN_SOURCE_RULE, "numbered checklist", "۲. گواهی صلاحیت پیمانکاری")
                .doesNotContain("[source | location]", "name the document", "منبع:");
    }

    @Test
    void customLlmSamplingParameters_areAppliedPerChatbotOnGlobalClientWithoutMutatingDefaults() {
        ChatClient chatClient = mock(ChatClient.class, Answers.RETURNS_DEEP_STUBS);
        ArgumentCaptor<org.springframework.ai.openai.OpenAiChatOptions.Builder> optsCaptor =
                ArgumentCaptor.forClass(org.springframework.ai.openai.OpenAiChatOptions.Builder.class);

        when(chatClient.prompt().messages(anyList()).options(optsCaptor.capture()).call().content())
                .thenReturn("ok");

        LlmService llm = new LlmService(chatClient, null);
        ReflectionTestUtils.setField(llm, "globalModel", "gaunernst/gemma-3-4b-it-int4-awq");

        ChatBot tunedBot = new ChatBot();
        tunedBot.setId(7L);
        tunedBot.setLlmProvider(ChatBot.LlmProvider.GLOBAL);
        tunedBot.setLlmTemperature(0.25);
        tunedBot.setLlmTopP(0.9);
        tunedBot.setLlmFrequencyPenalty(0.15);
        tunedBot.setLlmPresencePenalty(0.05);
        tunedBot.setLlmMaxTokens(512);

        String reply = llm.chatWithRag(tunedBot, List.of(), "سلام", LlmService.RagRetrievalResult.empty(), false);
        assertThat(reply).isEqualTo("ok");

        org.springframework.ai.openai.OpenAiChatOptions sent = optsCaptor.getValue().build();
        assertThat(sent.getTemperature()).isEqualTo(0.25);
        assertThat(sent.getTopP()).isEqualTo(0.9);
        assertThat(sent.getFrequencyPenalty()).isEqualTo(0.15);
        assertThat(sent.getPresencePenalty()).isEqualTo(0.05);
        assertThat(sent.getMaxCompletionTokens()).isEqualTo(512);
    }
}
