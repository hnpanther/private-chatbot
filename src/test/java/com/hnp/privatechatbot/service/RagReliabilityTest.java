package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.entity.ChatMessage;
import com.hnp.privatechatbot.service.tika.SmartTextChunker;
import com.hnp.privatechatbot.service.tika.SmartTextChunker.SourceUnit;
import com.hnp.privatechatbot.service.tika.SmartTextChunker.TextChunk;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** Guards against wrong sections, vague page citations, guessed answers and silently truncated prompts. */
class RagReliabilityTest {

    private final ChatClient client = mock(ChatClient.class, Answers.RETURNS_DEEP_STUBS);
    private final VectorStore vectors = mock(VectorStore.class);
    private final LlmService llm = new LlmService(client, vectors);

    private static ChatBot bot(ChatBot.LlmProvider provider) {
        ChatBot bot = new ChatBot();
        bot.setId(1L);
        bot.setRagEnabled(true);
        bot.setLlmProvider(provider);
        return bot;
    }

    /** Messages of the only model call made by {@link #llm}. */
    @SuppressWarnings("unchecked")
    private List<Message> sent() {
        ArgumentCaptor<List<Message>> captor = ArgumentCaptor.forClass(List.class);
        verify(client.prompt(), atLeastOnce()).messages(captor.capture());
        return captor.getValue();
    }

    @Test
    void numberedTableRowsAndContentsLinesDoNotBecomeSections() {
        String page = """
                ماده ۵ - شرایط پرداخت
                پرداخت پس از تحویل کالا انجام می‌شود.
                2.66 مواد شیمیایی 17
                3.2 دامنه کار ........ 12
                ۵-۳- پیش پرداخت پس از ارائه تضمین پرداخت می‌شود
                """ + "شرح پرداخت. ".repeat(40);
        List<String> paths = SmartTextChunker.chunkSections(List.of(new SourceUnit(1, "صفحه 1", page)), 200, 300, 20)
                .stream().map(TextChunk::sectionPath).toList();
        assertThat(paths).noneMatch(p -> p.contains("شیمیایی") || p.contains("دامنه کار"))
                .anyMatch(p -> p.contains("ماده ۵") && p.contains("پیش پرداخت"));
    }

    @Test
    void everySliceCitesOnlyItsOwnPagesAndBookmarksNeverHideThem() {
        List<SourceUnit> units = new ArrayList<>();
        // Tika returns PDF bookmarks outside every page.
        units.add(new SourceUnit(0, "", "1- تعاریف"));
        for (int page = 1; page <= 9; page++) {
            units.add(new SourceUnit(page, "صفحه " + page, ("نشان" + page + " متن پیوسته قرارداد. ").repeat(20)
                    + (page == 9 ? "\n1- تعاریف" : "")));
        }
        List<TextChunk> chunks = SmartTextChunker.chunkSections(units, 400, 600, 50);
        assertThat(chunks).hasSizeGreaterThan(8).allSatisfy(chunk -> {
            assertThat(chunk.unitNumber()).isPositive();
            assertThat(chunk.pageEnd() - chunk.unitNumber()).isBetween(0, 1);
            assertThat(chunk.unitLabel()).startsWith("صفحه " + chunk.unitNumber());
            for (int page = 1; page <= 9; page++) {
                if (chunk.text().contains("نشان" + page)) {
                    assertThat(page).isBetween(chunk.unitNumber(), chunk.pageEnd());
                }
            }
        });
        assertThat(chunks.getFirst().sectionPath()).isEmpty();

        // Text that exists only outside the pages is kept, without inventing a page for it.
        units.set(0, new SourceUnit(0, "", "متن پیوست داخلی"));
        TextChunk extra = SmartTextChunker.chunkSections(units, 400, 600, 50).getFirst();
        assertThat(extra.text()).contains("متن پیوست داخلی");
    }

    @Test
    void missingEvidenceForbidsGuessingButOnlyWhenRetrievalRan() {
        when(vectors.similaritySearch(any(SearchRequest.class))).thenReturn(List.of());
        ChatBot bot = bot(ChatBot.LlmProvider.GLOBAL);
        String question = "مبلغ وام ازدواج کارکنان چقدر است؟";
        var result = llm.retrieveRag(bot, List.of(), question);
        assertThat(result.noEvidence()).isTrue();
        llm.chatWithRag(bot, List.of(), question, result, false);
        assertThat(sent().getFirst().getText()).contains(LlmService.NO_EVIDENCE_INSTRUCTIONS);

        bot.setRagEnabled(false);
        assertThat(llm.retrieveRag(bot, List.of(), question).noEvidence()).isFalse();
    }

    @Test
    void disabledDocumentIsIgnoredEvenByABotWithoutTags() {
        var disabled = Document.builder().id("1").text("مرخصی سالانه ۲۶ روز است").score(0.95)
                .metadata(Map.of("source", "old.pdf", "document_scope", "DISABLED")).build();
        when(vectors.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(disabled));
        var result = llm.retrieveRag(bot(ChatBot.LlmProvider.GLOBAL), List.of(), "مرخصی سالانه چند روز است");
        assertThat(result.citations()).isEmpty();
        assertThat(result.noEvidence()).isTrue();
    }

    @Test
    void outageDuringRetrievalAlsoForbidsGuessing() {
        when(vectors.similaritySearch(any(SearchRequest.class))).thenThrow(new IllegalStateException("down"));
        assertThat(llm.retrieveRag(bot(ChatBot.LlmProvider.GLOBAL), List.of(), "شرایط مرخصی").noEvidence()).isTrue();
    }

    @Test
    void spreadsheetQuestionsMayNameColumnsAndKeepTheirHeader() {
        var doc = Document.builder().id("1").score(0.9)
                .text("نام کالا | قیمت | انبار\nپمپ سانتریفیوژ | 1200 | تهران\nشیر توپی | 300 | تهران")
                .metadata(Map.of("source", "stock.xlsx", "unit_label", "کاربرگ 1 | ردیف 1-2")).build();
        when(vectors.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(doc));
        var result = llm.retrieveRag(bot(ChatBot.LlmProvider.GLOBAL), List.of(), "قیمت پمپ سانتریفیوژ چقدر است");
        assertThat(result.contextText()).contains("نام کالا | قیمت | انبار", "1200").doesNotContain("شیر توپی");
        assertThat(result.citations()).singleElement()
                .satisfies(c -> assertThat(c.snippet()).startsWith("پمپ سانتریفیوژ"));
    }

    @Test
    void spreadsheetProfileSurvivesAndWeakRowsStayHidden() {
        String question = "تعداد کل ردیف انبار";
        var lookup = RagLookup.parse(question, question);
        var profile = new Document("آمار انبار\nتعداد 12", Map.of("source", "a.xlsx", "unit_label", "خلاصه جدول"));
        assertThat(lookup.matchingRows(profile)).isSameAs(profile);
        var weak = new Document("نام | کد\nانبار | 1", Map.of("source", "a.xlsx", "unit_label", "کاربرگ 1 | ردیف 1-1"));
        assertThat(lookup.matchingRows(weak)).isNull();
    }

    @Test
    void amountsAndDatesAreNotIdentifiers() {
        for (String question : List.of("مبلغ 500000000 ریال مربوط به کدام ضمانت است", "تا سقف ۵۰۰۰۰۰۰۰۰ مجاز است؟",
                "وام 250000000 تومان چه شرایطی دارد", "مهلت 14050720 برای چیست")) {
            assertThat(RagLookup.parse(question, question).identifier()).as(question).isNull();
        }
        for (String question : List.of("سند 123456789 را پیدا کن", "09120000000", "مبلغ 5000000 ریال برای پرونده 987654321")) {
            assertThat(RagLookup.parse(question, question).identifier()).as(question).isNotNull();
        }
    }

    @Test
    void ollamaWindowDropsOldestTurnsAndKeepsEvidence() {
        ReflectionTestUtils.setField(llm, "ollamaContextTokens", 8_500);
        ChatBot bot = bot(ChatBot.LlmProvider.OLLAMA);
        assertThat(llm.contextTokensFor(bot)).isEqualTo(8_500);
        assertThat(llm.contextTokensFor(bot(ChatBot.LlmProvider.GLOBAL))).isEqualTo(64_000);
        // The chatbot's own window wins in both directions, for every provider.
        for (var provider : ChatBot.LlmProvider.values()) {
            for (int own : new int[] {8_192, 128_000}) {
                ChatBot custom = bot(provider);
                custom.setLlmContextTokens(own);
                assertThat(llm.contextTokensFor(custom)).isEqualTo(own);
            }
        }

        List<ChatMessage> history = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            history.add(message(ChatMessage.Role.USER, "q" + i + " " + "x".repeat(900)));
            history.add(message(ChatMessage.Role.ASSISTANT, "a" + i + " " + "y".repeat(900)));
        }
        List<Message> messages = ReflectionTestUtils.invokeMethod(llm, "buildMessages", bot, history,
                "current", "EVIDENCE", false, true, List.of());
        assertThat(messages.stream().mapToInt(m -> m.getText().length()).sum())
                .isLessThanOrEqualTo(PromptBudget.window(8_500));
        assertThat(messages.getFirst().getText()).contains("EVIDENCE");
        assertThat(messages.get(1).getText()).startsWith("q").doesNotStartWith("q0");
        assertThat(messages.get(messages.size() - 2).getText()).startsWith("a9");
        assertThat(messages.getLast().getText()).isEqualTo("current");
    }

    private static ChatMessage message(ChatMessage.Role role, String content) {
        ChatMessage message = new ChatMessage();
        message.setRole(role);
        message.setContent(content);
        return message;
    }
}
