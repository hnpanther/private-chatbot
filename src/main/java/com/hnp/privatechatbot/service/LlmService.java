package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.dto.RagCitationDto;
import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.entity.ChatMessage;
import com.openai.client.OpenAIClientImpl;
import com.openai.core.ClientOptions;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.document.Document;
import org.springframework.ai.ollama.OllamaChatModel;
import org.springframework.ai.ollama.api.OllamaApi;
import org.springframework.ai.ollama.api.OllamaChatOptions;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.http.okhttp.SpringAiOpenAiHttpClient;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import reactor.core.publisher.Flux;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * Handles all synchronous and streaming LLM communication as well as pgVector RAG context retrieval.
 *
 * <p>Architectural highlights:
 * <ul>
 *   <li><b>Per-chatbot client cache:</b> Chatbots configured with {@code LlmProvider.GLOBAL} reuse
 *       {@code defaultChatClient}. Chatbots with custom {@code OPENAI_COMPATIBLE} or {@code OLLAMA}
 *       endpoints lazily build and cache dedicated {@link ChatClient} instances invalidated on save/delete.</li>
 *   <li><b>Real-time token streaming:</b> {@link #streamChat} returns a reactive {@link Flux} of token deltas
 *       consumed by {@code ChatApiController} to push Server-Sent Events (SSE) immediately to the browser.</li>
 *   <li><b>Latency controls:</b> Skips embedding/vector queries completely when {@code !chatBot.isRagEnabled()}
 *       and suppresses long reasoning blocks via {@code /no_think} directives when thinking is disabled.</li>
 *   <li><b>Scoped RAG &amp; citations:</b> Supports both legacy tag-based chunks ({@code chatbot_id}) and
 *       in-app uploaded {@code KnowledgeDocument} chunks ({@code GLOBAL} vs {@code SCOPED} chatbot IDs),
 *       returning structured {@link RagCitationDto} records alongside the prompt context.</li>
 * </ul>
 */
@Service
@Slf4j
public class LlmService {

    /** Bundle holding concatenated RAG prompt text and user-facing source citations. */
    public record RagRetrievalResult(String contextText, List<RagCitationDto> citations) {
        public static RagRetrievalResult empty() {
            return new RagRetrievalResult("", Collections.emptyList());
        }
    }

    private final ChatClient defaultChatClient;
    private VectorStore vectorStore;

    @Value("${spring.ai.openai.base-url}")
    private String globalBaseUrl;

    @Value("${spring.ai.openai.api-key}")
    private String globalApiKey;

    @Value("${spring.ai.openai.chat.model}")
    private String globalModel;

    @Value("${spring.ai.ollama.base-url:http://localhost:11434}")
    private String globalOllamaBaseUrl;

    @Value("${spring.ai.ollama.chat.model:llama3}")
    private String globalOllamaModel;

    @Value("${app.rag.top-k:5}")
    private int ragTopK = 5;

    @Value("${app.rag.query-history-turns:3}")
    private int ragQueryHistoryTurns = 3;

    @Value("${app.log.chat-details:false}")
    private boolean logChatDetails;

    /** TCP connection timeout in seconds for per-chatbot Ollama and OpenAI-compatible HTTP calls. */
    @Value("${app.llm.connect-timeout-seconds:15}")
    private int connectTimeoutSeconds = 15;

    /**
     * Response read timeout in seconds for LLM generation calls.
     * Local Ollama / vLLM reasoning models cold-load weights on the first request and may take
     * tens of seconds on CPU/laptop GPUs, exceeding Reactor Netty's 10-second default.
     */
    @Value("${app.llm.read-timeout-seconds:300}")
    private int readTimeoutSeconds = 300;

    /** Lazily-built, thread-safe cache of dedicated ChatClient instances keyed by chatbot ID. */
    private final ConcurrentHashMap<Long, ChatClient> clientCache = new ConcurrentHashMap<>();

    /**
     * Primary Spring constructor. {@link VectorStore} is wired optionally via {@link #setVectorStore}
     * so H2 test contexts that exclude {@code PgVectorStoreAutoConfiguration} start cleanly.
     */
    @Autowired
    public LlmService(ChatClient defaultChatClient) {
        this.defaultChatClient = defaultChatClient;
    }

    @Autowired(required = false)
    public void setVectorStore(VectorStore vectorStore) {
        this.vectorStore = vectorStore;
    }

    /** Greediest 2-arg constructor selected automatically by Mockito {@code @InjectMocks} in unit tests. */
    public LlmService(ChatClient defaultChatClient, VectorStore vectorStore) {
        this.defaultChatClient = defaultChatClient;
        this.vectorStore = vectorStore;
    }

    /**
     * Sends the conversation synchronously to the appropriate LLM and returns the full reply string.
     */
    public String chat(ChatBot chatBot, List<ChatMessage> history, String userMessage) {
        RagRetrievalResult rag = retrieveRag(chatBot, history, userMessage);
        return chatWithRag(chatBot, history, userMessage, rag, null);
    }

    /**
     * Sends the conversation synchronously using a pre-fetched {@link RagRetrievalResult} so callers
     * can persist both the generated answer and the grounded RAG source citations.
     */
    public String chatWithRag(ChatBot chatBot,
                              List<ChatMessage> history,
                              String userMessage,
                              RagRetrievalResult rag,
                              Boolean thinkingOverride) {
        log.debug("chatWithRag(): chatbotId={}, provider={}, historySize={}, ragEnabled={}",
                chatBot.getId(), chatBot.getLlmProvider(), history.size(), chatBot.isRagEnabled());

        if (logChatDetails) {
            for (int i = 0; i < history.size(); i++) {
                ChatMessage m = history.get(i);
                log.debug("  history[{}] {}: {}", i, m.getRole(), truncate(m.getContent(), 120));
            }
            log.debug("  userMessage: {}", truncate(userMessage, 300));
        }

        boolean allowThinking = thinkingOverride != null ? thinkingOverride : chatBot.isThinkingEnabled();
        String ragContext = rag != null ? rag.contextText() : "";
        List<Message> messages = buildMessages(chatBot, history, userMessage, ragContext, allowThinking);
        ChatClient client = resolveChatClient(chatBot);

        try {
            String response = client.prompt()
                    .messages(messages)
                    .call()
                    .content();
            String safeResponse = response != null ? response : "";
            log.debug("LLM response received: chatbotId={}, responseLength={}", chatBot.getId(), safeResponse.length());
            return safeResponse;
        } catch (Exception e) {
            log.error("LLM call failed: chatbotId={}, provider={}, error={}",
                    chatBot.getId(), chatBot.getLlmProvider(), e.getMessage(), e);
            throw new RuntimeException("LLM communication error: " + e.getMessage(), e);
        }
    }

    /**
     * Streams token chunks incrementally from the configured LLM using Spring AI's reactive {@code .stream()}.
     *
     * @param chatBot          target chatbot configuration
     * @param history          chronological preceding turns
     * @param userMessage      current user prompt
     * @param rag              pre-retrieved RAG context and citations (may be empty)
     * @param thinkingOverride optional per-request thinking flag override
     * @return reactive stream of non-empty text deltas
     */
    public Flux<String> streamChat(ChatBot chatBot,
                                   List<ChatMessage> history,
                                   String userMessage,
                                   RagRetrievalResult rag,
                                   Boolean thinkingOverride) {
        boolean allowThinking = thinkingOverride != null ? thinkingOverride : chatBot.isThinkingEnabled();
        String ragContext = rag != null ? rag.contextText() : "";
        List<Message> messages = buildMessages(chatBot, history, userMessage, ragContext, allowThinking);
        ChatClient client = resolveChatClient(chatBot);

        log.debug("streamChat(): chatbotId={}, provider={}, allowThinking={}, ragCitations={}",
                chatBot.getId(), chatBot.getLlmProvider(), allowThinking,
                rag != null ? rag.citations().size() : 0);

        return client.prompt()
                .messages(messages)
                .stream()
                .content()
                .filter(delta -> delta != null && !delta.isEmpty());
    }

    /**
     * Retrieves relevant RAG context chunks and structured source citations for the given turn.
     * Skips vector search completely when {@code !chatBot.isRagEnabled()} or when {@code VectorStore}
     * is unavailable, degrading gracefully on any error.
     */
    public RagRetrievalResult retrieveRag(ChatBot chatBot, List<ChatMessage> history, String userMessage) {
        if (!chatBot.isRagEnabled()) {
            log.debug("RAG skipped (disabled on chatbot id={})", chatBot.getId());
            return RagRetrievalResult.empty();
        }
        if (vectorStore == null) {
            log.debug("RAG skipped (VectorStore bean not available)");
            return RagRetrievalResult.empty();
        }
        String ragQuery = buildRagQuery(history, userMessage);
        return retrieveRagResult(chatBot, ragQuery);
    }

    /**
     * Removes the cached {@link ChatClient} for the given chatbot so updated settings apply immediately.
     */
    public void evictCache(Long chatBotId) {
        if (chatBotId != null) {
            clientCache.remove(chatBotId);
            log.debug("LLM client cache evicted for chatbot id={}", chatBotId);
        }
    }

    // ── Private helpers ───────────────────────────────────────────────────────

    private ChatClient resolveChatClient(ChatBot chatBot) {
        if (chatBot.getLlmProvider() == null
                || chatBot.getLlmProvider() == ChatBot.LlmProvider.GLOBAL) {
            log.debug("Using global ChatClient for chatbot id={}", chatBot.getId());
            return defaultChatClient;
        }
        return clientCache.computeIfAbsent(chatBot.getId(), id -> buildChatClient(chatBot));
    }

    private ChatClient buildChatClient(ChatBot chatBot) {
        log.info("Building dedicated LLM client: chatbotId={}, provider={}",
                chatBot.getId(), chatBot.getLlmProvider());
        return switch (chatBot.getLlmProvider()) {
            case OPENAI_COMPATIBLE -> buildOpenAiClient(chatBot);
            case OLLAMA            -> buildOllamaClient(chatBot);
            default                -> defaultChatClient;
        };
    }

    /**
     * Constructs a per-chatbot OpenAI-compatible client preserving custom {@code Authorization}
     * header schemes ({@code Bearer <key>} and {@code apikey <key>}).
     */
    private ChatClient buildOpenAiClient(ChatBot chatBot) {
        String baseUrl   = nonBlank(chatBot.getLlmBaseUrl(), globalBaseUrl);
        String storedKey = nonBlank(chatBot.getLlmApiKey(),  globalApiKey);
        String model     = nonBlank(chatBot.getLlmModel(),   globalModel);

        log.debug("Building OpenAI-compatible client: chatbotId={}, baseUrl={}, model={}",
                chatBot.getId(), baseUrl, model);

        final String authHeaderValue;
        final String bareKey;
        if (storedKey.startsWith("apikey ")) {
            authHeaderValue = storedKey;
            bareKey = storedKey.substring("apikey ".length()).trim();
        } else if (storedKey.startsWith("Bearer ")) {
            authHeaderValue = storedKey;
            bareKey = storedKey.substring("Bearer ".length()).trim();
        } else {
            authHeaderValue = "Bearer " + storedKey;
            bareKey = storedKey;
        }

        SpringAiOpenAiHttpClient springHttpClient = SpringAiOpenAiHttpClient.builder()
                .timeout(Duration.ofSeconds(readTimeoutSeconds))
                .interceptor(chain -> {
                    okhttp3.Request req = chain.request().newBuilder()
                            .header("Authorization", authHeaderValue)
                            .build();
                    return chain.proceed(req);
                })
                .build();

        ClientOptions clientOptions = ClientOptions.builder()
                .httpClient(springHttpClient)
                .baseUrl(baseUrl)
                .apiKey(bareKey)
                .build();

        OpenAIClientImpl openAiClientImpl = new OpenAIClientImpl(clientOptions);

        OpenAiChatModel chatModel = OpenAiChatModel.builder()
                .openAiClient(openAiClientImpl)
                .openAiClientAsync(openAiClientImpl.async())
                .options(OpenAiChatOptions.builder()
                        .model(model)
                        .maxCompletionTokens(3000)
                        .temperature(0.7)
                        .build())
                .build();

        return ChatClient.builder(chatModel).build();
    }

    /**
     * Constructs a per-chatbot Ollama client using {@link JdkClientHttpRequestFactory} so both
     * synchronous calls and streaming connections honor the configured timeouts.
     */
    private ChatClient buildOllamaClient(ChatBot chatBot) {
        String baseUrl = nonBlank(chatBot.getLlmBaseUrl(), globalOllamaBaseUrl);
        String model   = nonBlank(chatBot.getLlmModel(),   globalOllamaModel);

        log.debug("Building Ollama client: chatbotId={}, baseUrl={}, model={}, readTimeout={}s",
                chatBot.getId(), baseUrl, model, readTimeoutSeconds);

        HttpClient jdkHttpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(connectTimeoutSeconds))
                .build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(jdkHttpClient);
        requestFactory.setReadTimeout(Duration.ofSeconds(readTimeoutSeconds));

        RestClient.Builder restClientBuilder = RestClient.builder()
                .requestFactory(requestFactory);

        OllamaApi ollamaApi = OllamaApi.builder()
                .baseUrl(baseUrl)
                .restClientBuilder(restClientBuilder)
                .build();

        OllamaChatModel chatModel = OllamaChatModel.builder()
                .ollamaApi(ollamaApi)
                .options(OllamaChatOptions.builder()
                        .model(model)
                        .temperature(0.7)
                        .build())
                .build();

        return ChatClient.builder(chatModel).build();
    }

    /**
     * Builds the RAG search query by prepending the last {@code ragQueryHistoryTurns} user turns.
     */
    private String buildRagQuery(List<ChatMessage> history, String userMessage) {
        String recentHistory = history.stream()
                .filter(m -> m.getRole() == ChatMessage.Role.USER)
                .skip(Math.max(0, history.stream()
                        .filter(m -> m.getRole() == ChatMessage.Role.USER)
                        .count() - ragQueryHistoryTurns))
                .map(ChatMessage::getContent)
                .collect(Collectors.joining(" "));

        String ragQuery = recentHistory.isBlank() ? userMessage : recentHistory + " " + userMessage;
        if (logChatDetails) {
            log.debug("RAG query: {}", truncate(ragQuery, 300));
        }
        return ragQuery;
    }

    /**
     * Executes similarity search against {@code vector_store} and filters candidate chunks by:
     * <ol>
     *   <li>In-app uploaded document scope ({@code document_scope = GLOBAL} vs {@code SCOPED} with
     *       {@code assigned_chatbot_ids} matching {@code chatBot.getId()}).</li>
     *   <li>Legacy/external tag convention ({@code chatbot_id} metadata overlapping {@code ragFilterKey},
     *       or untagged shared documents).</li>
     * </ol>
     */
    private RagRetrievalResult retrieveRagResult(ChatBot chatBot, String query) {
        try {
            String rawKey = chatBot.getRagFilterKey() != null ? chatBot.getRagFilterKey().trim() : "";
            Set<String> filterTags = rawKey.isBlank()
                    ? Collections.emptySet()
                    : Arrays.stream(rawKey.split(","))
                            .map(String::trim)
                            .filter(s -> !s.isEmpty())
                            .collect(Collectors.toSet());

            int candidateK = rawKey.isBlank() ? ragTopK : ragTopK * 5;
            List<Document> candidates = vectorStore.similaritySearch(
                    SearchRequest.builder()
                            .query(query)
                            .topK(candidateK)
                            .build()
            );

            if (candidates == null || candidates.isEmpty()) {
                log.debug("RAG: no documents found for chatbot id={}, key='{}'", chatBot.getId(), rawKey);
                return RagRetrievalResult.empty();
            }

            List<Document> results = candidates.stream()
                    .filter(doc -> isDocumentVisibleToChatBot(doc, chatBot, filterTags))
                    .limit(ragTopK)
                    .toList();

            if (results.isEmpty()) {
                log.debug("RAG: 0 documents matched scope filter for chatbot id={}, key='{}'",
                        chatBot.getId(), rawKey);
                return RagRetrievalResult.empty();
            }

            log.debug("RAG: {} document(s) retrieved for chatbot id={}, key='{}'",
                    results.size(), chatBot.getId(), rawKey);

            List<String> contextBlocks = new ArrayList<>(results.size());
            Map<String, RagCitationDto> uniqueCitations = new LinkedHashMap<>();

            for (int i = 0; i < results.size(); i++) {
                Document doc = results.get(i);
                if (logChatDetails) {
                    log.debug("  RAG doc[{}] metadata={} | {}", i, doc.getMetadata(), truncate(doc.getText(), 200));
                }

                Map<String, Object> meta = doc.getMetadata() != null ? doc.getMetadata() : Collections.emptyMap();
                String source = extractSourceName(meta);
                String location = extractLocationLabel(meta);
                Long docId = extractDocumentId(meta);
                String text = doc.getText() != null ? doc.getText().trim() : "";

                if (!source.isBlank()) {
                    String header = location.isBlank()
                            ? "[منبع: " + source + "]"
                            : "[منبع: " + source + " | " + location + "]";
                    contextBlocks.add(header + "\n" + text);
                    String dedupeKey = source + "::" + location;
                    uniqueCitations.putIfAbsent(dedupeKey,
                            new RagCitationDto(source, location, buildCitationSnippet(text), docId));
                } else {
                    contextBlocks.add(text);
                }
            }

            return new RagRetrievalResult(
                    String.join("\n\n---\n\n", contextBlocks),
                    List.copyOf(uniqueCitations.values())
            );
        } catch (Exception e) {
            log.warn("RAG search failed for chatbot id={}", chatBot.getId(), e);
            return RagRetrievalResult.empty();
        }
    }

    /**
     * Determines whether a vector chunk is authorized for the given chatbot.
     */
    private boolean isDocumentVisibleToChatBot(Document doc, ChatBot chatBot, Set<String> filterTags) {
        Map<String, Object> meta = doc.getMetadata();
        if (meta == null || meta.isEmpty()) {
            return true;
        }

        // 1. Check in-app uploaded KnowledgeDocument scoping metadata if present
        Object scopeObj = meta.get("document_scope");
        if (scopeObj != null) {
            String scope = scopeObj.toString().trim();
            if ("GLOBAL".equalsIgnoreCase(scope)) {
                return true;
            }
            if ("SCOPED".equalsIgnoreCase(scope)) {
                Set<String> assignedIds = parseTagSet(meta.get("assigned_chatbot_ids"));
                if (chatBot.getId() != null && assignedIds.contains(String.valueOf(chatBot.getId()))) {
                    return true;
                }
                if (!filterTags.isEmpty()) {
                    Set<String> docTags = parseTagSet(meta.get("chatbot_id"));
                    return docTags.stream().anyMatch(filterTags::contains);
                }
                return false;
            }
        }

        // 2. Legacy / external vector chunks without document_scope
        if (filterTags.isEmpty()) {
            return true;
        }
        Object val = meta.get("chatbot_id");
        if (val == null) {
            return true; // untagged = shared across chatbots
        }
        Set<String> docTags = parseTagSet(val);
        if (docTags.isEmpty()) {
            return true;
        }
        return docTags.stream().anyMatch(filterTags::contains);
    }

    private Set<String> parseTagSet(Object rawValue) {
        if (rawValue == null) {
            return Collections.emptySet();
        }
        if (rawValue instanceof List<?> list) {
            return list.stream()
                    .map(Object::toString)
                    .map(String::trim)
                    .filter(s -> !s.isBlank())
                    .collect(Collectors.toSet());
        }
        String str = rawValue.toString().trim();
        if (str.isBlank()) {
            return Collections.emptySet();
        }
        return Arrays.stream(str.split(","))
                .map(String::trim)
                .filter(s -> !s.isBlank())
                .collect(Collectors.toSet());
    }

    private String extractSourceName(Map<String, Object> meta) {
        for (String key : List.of("source", "filename", "file_name", "title")) {
            Object v = meta.get(key);
            if (v != null && !v.toString().isBlank()) {
                return v.toString().trim();
            }
        }
        return "";
    }

    private String extractLocationLabel(Map<String, Object> meta) {
        Object unitLabel = meta.get("unit_label");
        if (unitLabel != null && !unitLabel.toString().isBlank()) {
            return unitLabel.toString().trim();
        }
        Object page = meta.get("page");
        if (page != null && !page.toString().isBlank() && !"0".equals(page.toString().trim())) {
            return "صفحه " + page.toString().trim();
        }
        Object chunkIdx = meta.get("chunk_index");
        if (chunkIdx != null && !chunkIdx.toString().isBlank()) {
            try {
                int idx = Integer.parseInt(chunkIdx.toString().trim()) + 1;
                return "بخش " + idx;
            } catch (NumberFormatException ignored) {
                return "بخش " + chunkIdx;
            }
        }
        return "";
    }

    private Long extractDocumentId(Map<String, Object> meta) {
        Object idObj = meta.get("document_id");
        if (idObj instanceof Number n) {
            return n.longValue();
        }
        if (idObj != null) {
            try {
                return Long.parseLong(idObj.toString().trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private String buildCitationSnippet(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        String collapsed = text.replaceAll("\\s+", " ").strip();
        return collapsed.length() <= 220 ? collapsed : collapsed.substring(0, 220) + "…";
    }

    /**
     * Assembles the full message list sent to the LLM:
     * {@code [SystemMessage] -> [history turns] -> [current UserMessage]}.
     */
    private List<Message> buildMessages(ChatBot chatBot,
                                        List<ChatMessage> history,
                                        String userMessage,
                                        String ragContext,
                                        boolean allowThinking) {
        List<Message> messages = new ArrayList<>();

        StringBuilder systemPrompt = new StringBuilder();
        if (chatBot.getSystemPrompt() != null && !chatBot.getSystemPrompt().isBlank()) {
            systemPrompt.append(chatBot.getSystemPrompt());
        } else {
            systemPrompt.append("You are a helpful enterprise assistant. Respond accurately and clearly in the same language the user writes in.");
        }
        if (ragContext != null && !ragContext.isBlank()) {
            systemPrompt.append("\n\nRelevant organizational knowledge base context:\n").append(ragContext);
        }
        if (!allowThinking) {
            systemPrompt.append("\n\nRespond directly and concisely without internal reasoning blocks or <think> tags. /no_think");
        }

        messages.add(new SystemMessage(systemPrompt.toString()));

        for (ChatMessage msg : history) {
            if (msg.getRole() == ChatMessage.Role.USER) {
                messages.add(new UserMessage(msg.getContent()));
            } else if (msg.getRole() == ChatMessage.Role.ASSISTANT) {
                messages.add(new AssistantMessage(stripThinkBlocksFromHistory(msg.getContent())));
            }
        }

        String finalUserPrompt = allowThinking ? userMessage : userMessage + " /no_think";
        messages.add(new UserMessage(finalUserPrompt));
        return messages;
    }

    /**
     * Strips verbose {@code <think>...</think>} chain-of-thought blocks from prior assistant turns
     * before re-sending history to the LLM, saving significant prompt processing latency and context window.
     */
    private String stripThinkBlocksFromHistory(String content) {
        if (content == null || !content.contains("<think>")) {
            return content != null ? content : "";
        }
        String stripped = content.replaceAll("(?is)<think>.*?</think>", "").trim();
        return stripped.isEmpty() ? content : stripped;
    }

    private String nonBlank(String value, String fallback) {
        return (value != null && !value.isBlank()) ? value : fallback;
    }

    private String truncate(String text, int maxLen) {
        if (text == null) return "(null)";
        return text.length() <= maxLen ? text : text.substring(0, maxLen) + "…";
    }
}
