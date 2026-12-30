package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.entity.ChatMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Answers;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.document.Document;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.*;

/**
 * Unit tests verifying Phase 1 &amp; Phase 2 capabilities in {@link LlmService}:
 * per-chatbot RAG skip toggle, native thinking control, token streaming,
 * scoped in-app document visibility, and grounded {@code RagCitationDto} extraction.
 */
@ExtendWith(MockitoExtension.class)
class LlmServiceStreamingAndScopedRagTest {

    @Mock(answer = Answers.RETURNS_DEEP_STUBS)
    ChatClient defaultChatClient;

    @Mock
    VectorStore vectorStore;

    @InjectMocks
    LlmService llmService;

    /** Build the same streamed response shape as Spring AI. */
    private ChatResponse chunk(String text) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
    }

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(llmService, "ragTopK", 5);
        ReflectionTestUtils.setField(llmService, "ragQueryHistoryTurns", 3);
    }

    @Test
    void retrieveRag_whenRagDisabledOnChatBot_skipsVectorStoreCompletely() {
        ChatBot bot = new ChatBot();
        bot.setId(1L);
        bot.setRagEnabled(false);

        LlmService.RagRetrievalResult res = llmService.retrieveRag(bot, List.of(), "سلام");

        assertThat(res.contextText()).isEmpty();
        assertThat(res.citations()).isEmpty();
        verifyNoInteractions(vectorStore);
    }

    @Test
    void retrieveRag_scopedDocument_onlyVisibleToAssignedChatBotsAndExtractsCitations() {
        ChatBot bot1 = new ChatBot();
        bot1.setId(1L);
        bot1.setRagEnabled(true);

        ChatBot bot2 = new ChatBot();
        bot2.setId(2L);
        bot2.setRagEnabled(true);

        Document scopedToBot1 = Document.builder().text("متن محرمانه چت‌بات ۱").metadata(Map.of(
                "document_id", 10L,
                "source", "hr-guide.pdf",
                "page", 3,
                "document_scope", "SCOPED",
                "assigned_chatbot_ids", "1,5"
        )).score(0.84).build();
        Document globalDoc = Document.builder().text("متن عمومی سازمان").metadata(Map.of(
                "document_id", 11L,
                "source", "general.md",
                "chunk_index", 0,
                "document_scope", "GLOBAL"
        )).score(0.84).build();

        when(vectorStore.similaritySearch(any(SearchRequest.class)))
                .thenReturn(List.of(scopedToBot1, globalDoc));

        LlmService.RagRetrievalResult bot1Rag = llmService.retrieveRag(bot1, List.of(), "سوال");
        assertThat(bot1Rag.citations()).hasSize(2);
        assertThat(bot1Rag.citations().get(0).source()).isEqualTo("hr-guide.pdf");
        assertThat(bot1Rag.citations().get(0).location()).isEqualTo("صفحه 3");

        LlmService.RagRetrievalResult bot2Rag = llmService.retrieveRag(bot2, List.of(), "سوال");
        assertThat(bot2Rag.citations()).hasSize(1);
        assertThat(bot2Rag.citations().getFirst().source()).isEqualTo("general.md");
        assertThat(bot2Rag.contextText()).doesNotContain("متن محرمانه چت‌بات ۱");
    }

    @Test
    @SuppressWarnings("unchecked")
    void streamChat_preservesUserTextAndSetsGlobalQwenOptions() {
        ChatBot bot = new ChatBot();
        bot.setId(1L);
        bot.setLlmProvider(ChatBot.LlmProvider.GLOBAL);
        bot.setThinkingEnabled(false);

        ChatMessage prevAssistantWithThink = new ChatMessage();
        prevAssistantWithThink.setRole(ChatMessage.Role.ASSISTANT);
        prevAssistantWithThink.setContent("<think>طولانی...</think>پاسخ کوتاه قبلی");

        // 1. Global Qwen requests use provider options and preserve the original question.
        ReflectionTestUtils.setField(llmService, "globalModel", "Qwen/Qwen3-4B-AWQ");
        ArgumentCaptor<List<Message>> msgCaptor = ArgumentCaptor.forClass(List.class);
        when(defaultChatClient.prompt().messages(msgCaptor.capture())
                .options(any(OpenAiChatOptions.Builder.class)).stream().chatResponse())
                .thenReturn(Flux.just("سلام", " ", "کاربر").map(this::chunk));

        List<String> tokens = llmService.streamChat(
                        bot, List.of(prevAssistantWithThink), "سوال جدید", LlmService.RagRetrievalResult.empty(), false)
                .collectList()
                .block();

        assertThat(tokens).containsExactly("سلام", " ", "کاربر");
        List<Message> sentQwen = msgCaptor.getValue();
        assertThat(sentQwen.get(1).getText()).isEqualTo("پاسخ کوتاه قبلی");
        assertThat(sentQwen.get(2).getText()).isEqualTo("سوال جدید");

        // 2. Non-Qwen3 model (e.g. Gemma 3 on vLLM) with blank systemPrompt -> no synthetic English SystemMessage,
        //    orphaned unanswered USER turns in history dropped, and no /no_think suffix appended
        ReflectionTestUtils.setField(llmService, "globalModel", "gaunernst/gemma-3-4b-it-int4-awq");
        ChatMessage orphanedFailedUserTurn = new ChatMessage();
        orphanedFailedUserTurn.setRole(ChatMessage.Role.USER);
        orphanedFailedUserTurn.setContent("پیام خطاخورده قبلی");

        when(defaultChatClient.prompt().messages(msgCaptor.capture()).stream().chatResponse())
                .thenReturn(Flux.just(chunk("ok")));
        llmService.streamChat(
                        bot, List.of(prevAssistantWithThink, orphanedFailedUserTurn), "سوال جدید",
                        LlmService.RagRetrievalResult.empty(), false)
                .collectList()
                .block();
        List<Message> sentGemma = msgCaptor.getValue();
        assertThat(sentGemma).hasSize(2);
        assertThat(sentGemma.get(0).getText()).isEqualTo("پاسخ کوتاه قبلی");
        assertThat(sentGemma.get(1).getText()).isEqualTo("سوال جدید");
    }

    @Test
    void streamChat_repetitionLoopGuard_cutsOffRunawayRepeatedTokens() {
        ChatBot bot = new ChatBot();
        bot.setId(2L);
        bot.setLlmProvider(ChatBot.LlmProvider.GLOBAL);
        ReflectionTestUtils.setField(llmService, "globalModel", "gaunernst/gemma-3-4b-it-int4-awq");

        List<String> runawayStream = new java.util.ArrayList<>();
        runawayStream.add("سلام، چطور");
        for (int i = 0; i < 40; i++) {
            runawayStream.add(" و");
        }
        when(defaultChatClient.prompt().messages(anyList()).stream().chatResponse())
                .thenReturn(Flux.fromIterable(runawayStream).map(this::chunk));

        List<String> emitted = new java.util.ArrayList<>();
        var terminal = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        llmService.streamChat(
                        bot, List.of(), "سلام", LlmService.RagRetrievalResult.empty(), false)
                .doOnNext(emitted::add)
                .doOnError(terminal::set)
                .onErrorComplete()
                .blockLast();

        assertThat(emitted).isNotEmpty();
        assertThat(emitted.size()).isLessThan(20);
        assertThat(emitted.getFirst()).isEqualTo("سلام، چطور");
        // Repetition guard must signal TRUNCATED so failed regenerations never overwrite a prior reply (A12).
        assertThat(terminal.get()).isNotNull();
        assertThat(ChatStream.classify(terminal.get())).isEqualTo(ChatStream.Failure.TRUNCATED);
    }
}
