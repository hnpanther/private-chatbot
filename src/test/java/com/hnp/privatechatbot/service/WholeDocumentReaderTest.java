package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.dto.RagCitationDto;
import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.repository.RagTextRepository;
import com.hnp.privatechatbot.service.LlmService.RagRetrievalResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.ai.document.Document;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Summaries and checklists read the complete document within a fixed budget and never hide a gap. */
class WholeDocumentReaderTest {

    private final LlmService llm = mock(LlmService.class);
    private final RagTextRepository text = mock(RagTextRepository.class);
    private final WholeDocumentReader reader = new WholeDocumentReader(llm, text);
    private final ChatBot bot = new ChatBot();
    private final List<String> asked = new ArrayList<>();

    @BeforeEach
    void setUp() {
        bot.setId(1L);
        when(llm.isDocumentVisibleToChatBot(any(), any(), any(), anyBoolean())).thenReturn(true);
        when(llm.ask(any(), anyString(), anyString())).thenAnswer(call -> {
            asked.add(call.getArgument(1) + "\n" + call.getArgument(2));
            return "- نکته " + asked.size();
        });
    }

    @ParameterizedTest
    @CsvSource({"روش اجرایی خرید را خلاصه کن, true", "چک‌لیست ممیزی این سند را بده, true", "همهٔ الزامات این سند چیست؟, true",
            "فهرست مدارک لازم, true", "make a checklist, true", "summarize this document, true",
            "سقف خرید چقدر است؟, false", "قیمت تمام شده چند است؟, false", "خلاصه‌تر بگو, false",
            "بند ۴ را خلاصه کن, false", "خلاصه صفحه 3, false", "فهرست مناقصات, false"})
    void recognizesQuestionsAboutACompleteDocument(String question, boolean whole) {
        assertThat(WholeDocumentReader.isWhole(question)).isEqualTo(whole);
    }

    private RagRetrievalResult found(long... documents) {
        var citations = java.util.Arrays.stream(documents)
                .mapToObj(id -> new RagCitationDto("d" + id + ".docx", "صفحه 1", "s", id)).toList();
        return new RagRetrievalResult("[منبع: d1.docx | صفحه 1]\nقطعه", citations);
    }

    private void document(int chunks, int size, int room) {
        when(text.wholeDocument(1)).thenReturn(IntStream.range(0, chunks).mapToObj(i -> Document.builder().id("c" + i)
                .text("متن" + i + "x".repeat(size)).metadata(Map.of("source", "d1.docx", "document_id", 1, "page", i + 1)).build()).toList());
        when(llm.evidenceRoom(any(), any(), anyString())).thenReturn(room);
    }

    private RagRetrievalResult read(RagRetrievalResult found, boolean hidden) {
        return reader.read(bot, List.of(), "این سند را خلاصه کن", found, hidden, WholeDocumentReader.Progress.NONE);
    }

    @Test
    void aShortDocumentIsSentCompletelyWithoutExtraCalls() {
        document(12, 100, 20_000);
        var result = read(found(1, 1), false);
        assertThat(result.contextText()).contains("[منبع: d1.docx | صفحه 1]", "متن0", "متن11");
        assertThat(result.appendix()).isNull();
        assertThat(result.readChars()).isZero();
        assertThat(result.citations()).extracting(RagCitationDto::location).contains("کل سند");
        verify(llm, never()).ask(any(), any(), any());
        assertThat(result.withoutSources().contextText()).contains("متن11").doesNotContain("docx", "صفحه");
    }

    @Test
    void aLongDocumentIsReadInPartsAndEveryChunkIsSentOnce() {
        document(30, 1_000, 10_000);
        List<String> progress = new ArrayList<>();
        var result = reader.read(bot, List.of(), "این سند را خلاصه کن", found(1, 1), false,
                (part, total) -> progress.add(part + "/" + total));
        assertThat(progress).hasSize(asked.size()).startsWith("1/" + asked.size());
        String all = String.join("\n", asked);
        for (int i = 0; i < 30; i++) assertThat(all.split("متن" + i + "x", -1)).as("chunk " + i).hasSize(2);
        assertThat(asked).allSatisfy(call -> assertThat(call.length()).isLessThan(10_000));
        assertThat(result.contextText()).contains("نکته 1", "نکته " + asked.size(), "| صفحه 1 تا صفحه ");
        assertThat(result.contextText().length()).isLessThan(10_000);
        assertThat(result.appendix()).isNull();
        // The reading is part of the used tokens.
        assertThat(ChatService.estimatePromptTokens(List.of(), "q", result)).isGreaterThan(9_000);
    }

    @Test
    void aDocumentBeyondTheBudgetNamesTheUnreadPages() {
        ReflectionTestUtils.setField(reader, "maxCalls", 2);
        document(30, 1_000, 10_000);
        var result = read(found(1, 1), false);
        verify(llm, times(2)).ask(any(), any(), any());
        assertThat(result.appendix()).contains("کل سند را پوشش نمی‌دهد", "صفحه 30");
        assertThat(result.ownInstructions()).isFalse();
        // The locations are sources, so this user receives only the numbers.
        var hidden = read(found(1, 1), true).withoutSources();
        assertThat(hidden.appendix()).contains("بخش از").doesNotContain("صفحه");
        assertThat(asked.getLast()).doesNotContain("[صفحه", "docx");
    }

    @Test
    void aFailedPartIsReportedAndRepeatedFailuresStopTheReading() {
        document(30, 1_000, 10_000);
        when(llm.ask(any(), anyString(), anyString())).thenReturn("- نکته").thenThrow(new IllegalStateException("down"));
        var result = read(found(1, 1), false);
        assertThat(result.contextText()).contains("- نکته");
        assertThat(result.appendix()).contains("پوشش نمی‌دهد");
        verify(llm, times(3)).ask(any(), any(), any());

        org.mockito.Mockito.doThrow(new IllegalStateException("down")).when(llm).ask(any(), anyString(), anyString());
        var original = found(1, 1);
        assertThat(read(original, false)).isSameAs(original);
    }

    @Test
    void partsWithoutRelevantContentAreNotReportedAsUnread() {
        document(30, 1_000, 10_000);
        when(llm.ask(any(), anyString(), anyString())).thenReturn("- نکته", "NONE");
        var result = read(found(1, 1), false);
        assertThat(result.appendix()).isNull();
        assertThat(result.contextText()).doesNotContain("NONE");
    }

    @Test
    void leavingTheConversationStopsTheReading() {
        document(30, 1_000, 10_000);
        assertThatThrownBy(() -> reader.read(bot, List.of(), "خلاصه کن", found(1, 1), false, (part, total) -> part < 2))
                .isInstanceOf(WholeDocumentReader.Cancelled.class);
        verify(llm, times(1)).ask(any(), any(), any());
    }

    @Test
    void otherResultsStayUnchanged() {
        for (var result : List.of(found(1, 2), found(1), RagRetrievalResult.notFound(), found())) {
            assertThat(read(result, false)).isSameAs(result);
        }
        var single = found(1, 1);
        assertThat(reader.read(bot, List.of(), "سقف خرید؟", single, false, WholeDocumentReader.Progress.NONE)).isSameAs(single);
        bot.setPublicAccess(true);
        assertThat(read(single, false)).isSameAs(single);
        bot.setPublicAccess(false);
        ReflectionTestUtils.setField(reader, "maxCalls", 0);
        assertThat(read(single, false)).isSameAs(single);
        verifyNoInteractions(text);
    }

    @Test
    void aCatalogResultWithoutMatchingPassagesIsStillRead() {
        document(3, 100, 20_000);
        var trace = new RagCitationDto.Diagnostics("DOCUMENT_QA", "IMS_PROCEDURE", "imspr005", 1, 1, 1, 3, 0, false);
        var catalog = new RagRetrievalResult("", List.of(new RagCitationDto("d1.docx", "صفحه 1", "s", 1L,
                Set.of(RagCitationDto.Method.METADATA)).withDiagnostics(trace)), "در اسناد انتخاب‌شده شواهد کافی پیدا نشد.");
        var result = read(catalog, false);
        assertThat(result.directAnswer()).isNull();
        assertThat(result.contextText()).contains("متن2");
        assertThat(result.citations().getFirst().diagnostics().modelUsed()).isTrue();
    }

    @Test
    void chunksThatAreNoLongerAuthorizedAreNotRead() {
        document(3, 100, 20_000);
        when(llm.isDocumentVisibleToChatBot(any(), any(), any(), anyBoolean())).thenReturn(false);
        var result = found(1, 1);
        assertThat(read(result, false)).isSameAs(result);
    }
}
