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
import org.springframework.ai.document.Document;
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
 * per-chatbot RAG skip toggle, Thinking ({@code /no_think}) control, token streaming,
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

        Document scopedToBot1 = new Document("متن محرمانه چت‌بات ۱", Map.of(
                "document_id", 10L,
                "source", "hr-guide.pdf",
                "page", 3,
                "document_scope", "SCOPED",
                "assigned_chatbot_ids", "1,5"
        ));
        Document globalDoc = new Document("متن عمومی سازمان", Map.of(
                "document_id", 11L,
                "source", "general.md",
                "chunk_index", 0,
                "document_scope", "GLOBAL"
        ));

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
    void streamChat_emitsTokenDeltasAndInjectsNoThinkWhenThinkingDisabled() {
        ChatBot bot = new ChatBot();
        bot.setId(1L);
        bot.setLlmProvider(ChatBot.LlmProvider.GLOBAL);
        bot.setThinkingEnabled(false);

        ChatMessage prevAssistantWithThink = new ChatMessage();
        prevAssistantWithThink.setRole(ChatMessage.Role.ASSISTANT);
        prevAssistantWithThink.setContent("<think>طولانی...</think>پاسخ کوتاه قبلی");

        ArgumentCaptor<List<Message>> msgCaptor = ArgumentCaptor.forClass(List.class);
        when(defaultChatClient.prompt().messages(msgCaptor.capture()).stream().content())
                .thenReturn(Flux.just("سلام", " ", "کاربر"));

        List<String> tokens = llmService.streamChat(
                        bot, List.of(prevAssistantWithThink), "سوال جدید", LlmService.RagRetrievalResult.empty(), false)
                .collectList()
                .block();

        assertThat(tokens).containsExactly("سلام", " ", "کاربر");
        List<Message> sent = msgCaptor.getValue();
        // Prior <think> block stripped from history, and /no_think appended to final prompt
        assertThat(sent.get(1).getText()).isEqualTo("پاسخ کوتاه قبلی");
        assertThat(sent.get(2).getText()).endsWith("/no_think");
    }
}
