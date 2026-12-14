package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.dto.RagCitationDto;
import com.hnp.privatechatbot.dto.RagCitationDto.Method;
import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.entity.Role;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.repository.RagTextRepository;
import org.junit.jupiter.api.Test;
import com.hnp.privatechatbot.util.AnswerText;
import reactor.core.publisher.Flux;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.UnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

/** Checks retrieval, record isolation and the administrator-only provenance boundary offline. */
class HybridRagTest {
    private final VectorStore vectors = mock(VectorStore.class);
    private final RagTextRepository text = mock(RagTextRepository.class);
    private final LlmService llm = new LlmService(null, vectors);
    private final ChatBot bot = new ChatBot();

    /** Exercise the real visibility and record filter on simulated database candidates. */
    private void candidates(Document... docs) {
        bot.setId(1L);
        bot.setRagEnabled(true);
        llm.setTextRepository(text);
        when(text.search(nullable(String.class), anyList(), anyInt(), any())).thenAnswer(call -> {
            UnaryOperator<Document> filter = call.getArgument(3);
            return List.of(docs).stream().map(filter).filter(Objects::nonNull).toList();
        });
    }

    /** Create a scoped legacy chunk containing a lookup table. */
    private Document sheet(String id, String rows) {
        return new Document(rows, Map.of("source", "directory.xlsx", "document_scope", "SCOPED",
                "assigned_chatbot_ids", id));
    }

    @Test
    void exactPhoneVariantsNeverSendUnrelatedRowsOrInvokeEmbeddings() {
        candidates(sheet("2", "hidden 09120000000"),
                sheet("1", "other 09120000001\nmatch ۰۹۱۲-۰۰۰-۰۰۰۰\nlong 111912000000012"));
        for (String value : List.of("9120000000", "٠٩١٢٠٠٠٠٠٠٠", "+98 912 000 0000", "۰۰۹۸۹۱۲۰۰۰۰۰۰۰")) {
            var result = llm.retrieveRag(bot, List.of(), "شماره تلفن " + value + " مال کیه؟");
            assertThat(result.contextText()).contains("match").doesNotContain("hidden", "long", "other");
            assertThat(result.citations().getFirst().methods()).containsExactly(Method.EXACT);
            assertThat(result.citations().getFirst().snippet()).doesNotContain("other");
        }
        assertThat(llm.retrieveRag(bot, List.of(), "09129999999").citations()).isEmpty();
        verifyNoInteractions(vectors);
    }

    @Test
    void simplePhoneOwnerLookupUsesNoModelAndReturnsOnlyTheVerifiedName() {
        candidates(new Document("واحد ۱۲۳۴ الف نمونه ۰۹۱۲۰۰۰۰۰۰۰ ۱۲۳۴۵۶۷۸۹۰",
                Map.of("document_id", 9L, "source", "directory.xlsx", "page", 1)));
        when(text.worksheetHeader(9L, "1")).thenReturn(
                "واحد کارمند کد پرسنلی کارمند نام و نام خانوادگی کارمند تلفن همراه کارمند شماره ملی کارمند");
        String question = "شماره 9120000000 مال کیه";
        var result = llm.retrieveRag(bot, List.of(), question);
        String expected = "این شماره متعلق به الف نمونه است.";
        assertThat(llm.chatWithRag(bot, List.of(), question, result, false)).isEqualTo(expected);
        assertThat(llm.streamChat(bot, List.of(), question, result, false).blockFirst()).isEqualTo(expected);
        assertThat(result.citations().getFirst().semanticScore()).isNull();
        bot.setSystemPrompt("Only answer policy questions");
        assertThat(llm.retrieveRag(bot, List.of(), question).directAnswer()).isNull();
        verifyNoInteractions(vectors);
    }

    @Test
    void ambiguousOrUnknownLayoutDoesNotInventAnOwner() {
        String q = "شماره 9120000000 مال کیه";
        var lookup = RagLookup.parse(q, q);
        var first = sheet("1", "الف 09120000000");
        assertThat(PhoneOwnerLookup.answer(List.of(first), lookup, "نام و نام خانوادگی تلفن همراه"))
                .isEqualTo("این شماره متعلق به الف است.");
        assertThat(PhoneOwnerLookup.answer(List.of(first), lookup, "شناسه")).isNull();
        assertThat(PhoneOwnerLookup.answer(List.of(first, sheet("1", "ب 09120000000")), lookup, "نام همراه"))
                .contains("چند ردیف").doesNotContain("الف");
    }

    @Test
    void reasoningIsNeverEmittedEvenWhenSplitAcrossProviderDeltas() {
        var stream = Flux.just("<tho", "ught>private", "</th", "ought>", "جواب", "<THINK>", "hidden");
        assertThat(AnswerText.visible(stream).collectList().block()).containsExactly("جواب");
        assertThat(AnswerText.clean("<think>private</think><thought>notes</thought>answer")).isEqualTo("answer");
        assertThat(AnswerText.clean("2 < 3")).isEqualTo("2 < 3");
        assertThat(AnswerText.clean("preamble <think>notes <think>more")).isEmpty();
        assertThat(AnswerText.clean("<thought>incomplete")).isEmpty();
        assertThat(AnswerText.clean("\n</think>planning <think>incomplete")).isEmpty();
        assertThat(AnswerText.clean("\n</think>actual answer")).contains("actual answer");
    }

    @Test
    void personnelCodeRequiresDigitBoundaries() {
        candidates(sheet("1", "first 3211\nsecond ۳۲۱"));
        assertThat(llm.retrieveRag(bot, List.of(), "کد پرسنلی 321").contextText())
                .contains("second").doesNotContain("first");
        verifyNoInteractions(vectors);
    }

    @Test
    void nameMustMatchWithinOneRecord() {
        candidates(sheet("1", "سارا الف ۱\nبهرام مثالی ۲\nسارا مثالی ۳"));
        assertThat(llm.retrieveRag(bot, List.of(), "شماره تلفن سارا مثالي رو بده").contextText())
                .contains("سارا مثالی").doesNotContain("الف", "بهرام");
    }

    @Test
    void keywordSurvivesEmbeddingOutageAndRejectsUnauthorizedPassage() {
        candidates(new Document("نصب باسکول", Map.of("source", "manual.pdf")),
                new Document("hidden", Map.of("document_scope", "SCOPED", "assigned_chatbot_ids", "2")));
        when(vectors.similaritySearch(any(SearchRequest.class))).thenThrow(new IllegalStateException());
        var result = llm.retrieveRag(bot, List.of(), "باسكول چیه؟");
        verify(text).search(isNull(), eq(List.of("باسکول")), anyInt(), any());
        assertThat(result.contextText()).contains("باسکول").doesNotContain("hidden");
        assertThat(result.citations().getFirst().methods()).containsExactly(Method.KEYWORD);
    }

    @Test
    void duplicatePassageKeepsBothMethodsAndTextFailurePreservesSemanticResults() {
        var doc = Document.builder().id("1").text("باسکول").metadata(Map.of("source", "guide")).score(0.9).build();
        candidates(doc);
        when(vectors.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(doc));
        var result = llm.retrieveRag(bot, List.of(), "باسکول");
        assertThat(result.contextText()).containsOnlyOnce("باسکول");
        assertThat(result.citations().getFirst().methods()).containsExactlyInAnyOrder(Method.KEYWORD, Method.SEMANTIC);
        assertThat(result.citations().getFirst().semanticScore()).isEqualTo(0.9);
        var stronger = new RagCitationDto("guide", "", "best", null, Set.of(Method.SEMANTIC), 0.94);
        var merged = result.citations().getFirst().mergeMethods(stronger);
        assertThat(merged.semanticScore()).isEqualTo(0.94);
        assertThat(merged.snippet()).isEqualTo("best");
        doThrow(new IllegalStateException()).when(text).search(isNull(), anyList(), anyInt(), any());
        assertThat(llm.retrieveRag(bot, List.of(), "باسکول").citations().getFirst().methods())
                .containsExactly(Method.SEMANTIC);
    }

    @Test
    void genericWordAloneDoesNotAttachUnrelatedManual() {
        candidates(new Document("نصب دستگاه", Map.of("source", "printer.pdf")),
                new Document("راهنما", Map.of("source", "باسکول.pdf")));
        var result = llm.retrieveRag(bot, List.of(), "روش نصب باسکول چیست؟");
        assertThat(result.contextText()).contains("باسکول.pdf").doesNotContain("printer.pdf");
    }

    @Test
    void provenanceIsStoredButOnlyAdministratorsReceiveIt() {
        var sources = List.of(new RagCitationDto("guide", "page", "text", 1L, Set.of(Method.KEYWORD, Method.SEMANTIC), 0.875));
        var stored = RagCitationDto.fromJson(RagCitationDto.toJson(sources));
        var viewer = new User();
        assertThat(ChatService.visibleCitations(viewer, stored)).isEmpty();
        viewer.setRoles(Set.of(new Role("ROLE_DEPT_ADMIN", "Manager")));
        String limited = RagCitationDto.toJson(ChatService.visibleCitations(viewer, stored));
        assertThat(limited).contains("guide").doesNotContain("methods", "KEYWORD", "semanticScore", "0.875");
        assertThat(RagCitationDto.fromJson(limited).getFirst().methods()).isEmpty();
        viewer.setRoles(Set.of(new Role("ROLE_ADMIN", "Administrator")));
        assertThat(ChatService.visibleCitations(viewer, stored)).isEqualTo(sources);
    }
}
