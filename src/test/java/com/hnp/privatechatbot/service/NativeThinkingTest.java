package com.hnp.privatechatbot.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hnp.privatechatbot.entity.ChatBot;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;

import static org.assertj.core.api.Assertions.assertThat;

/** Verify serialized model requests over loopback, including options merged into cached clients. */
class NativeThinkingTest {
    private final ObjectMapper json = new ObjectMapper();
    private final LinkedBlockingQueue<JsonNode> requests = new LinkedBlockingQueue<>();
    private final LlmService service = new LlmService(null, null);
    private final ChatBot bot = new ChatBot();
    private final LinkedBlockingQueue<String> paths = new LinkedBlockingQueue<>();
    private volatile boolean refuseThinking;
    private HttpServer server;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                JsonNode request = json.readTree(exchange.getRequestBody());
                requests.add(request);
                paths.add(exchange.getRequestURI().getPath());
                if (refuseThinking && request.path("think").asBoolean()) {
                    byte[] refusal = "{\"error\":\"\\\"qwen3\\\" does not support thinking\"}".getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(400, refusal.length);
                    exchange.getResponseBody().write(refusal);
                    return;
                }
                boolean stream = request.path("stream").asBoolean();
                boolean ollama = exchange.getRequestURI().getPath().equals("/api/chat");
                String message = "{\"role\":\"assistant\",\"content\":\"ok\"}";
                String type = "application/json";
                String body;
                if (ollama) {
                    body = "{\"model\":\"qwen3\",\"message\":" + message + ",\"done\":true}\n";
                    if (stream) type = "application/x-ndjson";
                } else {
                    String field = stream ? "delta" : "message";
                    body = "{\"id\":\"test\",\"model\":\"qwen3\",\"created\":1,\"object\":\"chat.completion"
                            + (stream ? ".chunk" : "") + "\",\"choices\":[{\"index\":0,\"" + field
                            + "\":" + message + ",\"finish_reason\":\"stop\"}]}";
                    if (stream) {
                        type = "text/event-stream";
                        body = "data: " + body + "\n\ndata: [DONE]\n\n";
                    }
                }
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", type);
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        bot.setId(5L);
        bot.setThinkingEnabled(false);
        bot.setLlmModel("Qwen3.5-35B-A3B");
        bot.setLlmProvider(ChatBot.LlmProvider.OPENAI_COMPATIBLE);
        bot.setLlmApiKey("apikey local-test");
        bot.setLlmBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        bot.setLlmMaxTokens(512);
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    /** Exercise both transports on the same cached client. */
    private JsonNode send(boolean stream, Boolean override) {
        String answer = stream
                ? service.streamChat(bot, List.of(), "سلام", null, override).collectList().map(parts -> String.join("", parts)).block()
                : service.chatWithRag(bot, List.of(), "سلام", null, override);
        assertThat(answer).isEqualTo("ok");
        JsonNode body = requests.remove();
        assertThat(body.path("model").asText()).isEqualTo(bot.getLlmModel());
        assertThat(body.path("stream").asBoolean()).isEqualTo(stream);
        assertThat(body.path("messages").findValuesAsText("content")).endsWith("سلام");
        return body;
    }

    @Test
    void qwenUsesBooleanTemplateFlagAndPreservesModelDefaults() {
        JsonNode first = send(false, null);
        assertThat(first.path("max_completion_tokens").asInt()).isEqualTo(512);
        assertThat(first.at("/chat_template_kwargs/enable_thinking")).isEqualTo(json.valueToTree(false));
        assertThat(send(true, true).at("/chat_template_kwargs/enable_thinking")).isEqualTo(json.valueToTree(true));
        assertThat(send(false, null).at("/chat_template_kwargs/enable_thinking")).isEqualTo(json.valueToTree(false));
    }

    @Test
    void ollamaUsesNativeTopLevelBoolean() {
        bot.setLlmProvider(ChatBot.LlmProvider.OLLAMA);
        JsonNode first = send(false, true);
        assertThat(first.at("/options/num_predict").asInt()).isEqualTo(512);
        assertThat(first.at("/options/num_ctx").asInt()).isEqualTo(16_384);
        assertThat(first.path("think")).isEqualTo(json.valueToTree(true));
        assertThat(send(true, false).path("think")).isEqualTo(json.valueToTree(false));
    }

    /** The first refusal is repeated without the option, and later turns do not ask again. */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void ollamaModelWithoutThinkingStillAnswers(boolean stream) {
        bot.setLlmProvider(ChatBot.LlmProvider.OLLAMA);
        refuseThinking = true;
        assertThat(send(stream, true).path("think").asBoolean()).isTrue();
        assertThat(requests.remove().has("think")).isFalse();
        assertThat(send(stream, true).has("think")).isFalse();
        assertThat(requests).isEmpty();
        // Saving the chatbot may select another model, so the option is tried again.
        service.evictCache(bot.getId());
        assertThat(send(stream, true).path("think").asBoolean()).isTrue();
    }

    @Test
    void ollamaReceivesPenaltiesOwnWindowAndACorrectPath() {
        bot.setLlmProvider(ChatBot.LlmProvider.OLLAMA);
        bot.setLlmFrequencyPenalty(0.5);
        bot.setLlmPresencePenalty(0.4);
        bot.setLlmContextTokens(32_768);
        String address = bot.getLlmBaseUrl();
        for (String suffix : List.of("", "/", "/v1", "/v1/", "/api")) {
            bot.setLlmBaseUrl(address + suffix);
            service.evictCache(bot.getId());
            JsonNode options = send(false, false).path("options");
            assertThat(paths.remove()).as(suffix).isEqualTo("/api/chat");
            assertThat(options.path("num_ctx").asInt()).isEqualTo(32_768);
            assertThat(options.path("frequency_penalty").asDouble()).isEqualTo(0.5);
            assertThat(options.path("presence_penalty").asDouble()).isEqualTo(0.4);
        }
        // The chatbot's own value is also sent when the global value is left to the server.
        ReflectionTestUtils.setField(service, "ollamaContextTokens", 0);
        assertThat(send(true, false).at("/options/num_ctx").asInt()).isEqualTo(32_768);
        bot.setLlmContextTokens(null);
        assertThat(send(true, false).path("options").has("num_ctx")).isFalse();
    }

    @Test
    void concurrentRequestsOnOneClientRetainTheirOwnOverride() throws Exception {
        try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var tasks = new java.util.ArrayList<java.util.concurrent.Future<String>>();
            for (int i = 0; i < 8; i++) {
                boolean thinking = i % 2 == 0;
                tasks.add(pool.submit(() -> service.chatWithRag(bot, List.of(),
                        "request-" + thinking, null, thinking)));
            }
            for (var task : tasks) assertThat(task.get()).isEqualTo("ok");
        }
        assertThat(requests).hasSize(8);
        for (var body : requests) {
            var contents = body.path("messages").findValuesAsText("content");
            var option = body.at("/chat_template_kwargs/enable_thinking");
            assertThat(option.isBoolean()).isTrue();
            assertThat(contents.getLast()).isEqualTo("request-" + option.booleanValue());
        }
    }

    @Test
    void fixedAndUnrelatedModelsOmitTheExtension() {
        for (String model : List.of("Qwen3-4B-Thinking-2507", "Qwen3-4B-Instruct-2507", "llama3")) {
            bot.setLlmModel(model);
            service.evictCache(bot.getId());
            JsonNode plain = send(false, false);
            assertThat(plain.has("enable_thinking") || plain.has("chat_template_kwargs")).isFalse();
        }
    }

    @Test
    void gatewayFormatCanBeChangedOrDisabled() {
        ReflectionTestUtils.setField(service, "qwenThinkingMode", LlmService.QwenThinkingMode.TOP_LEVEL);
        assertThat(send(false, false).path("enable_thinking")).isEqualTo(json.valueToTree(false));
        ReflectionTestUtils.setField(service, "qwenThinkingMode", LlmService.QwenThinkingMode.DISABLED);
        JsonNode plain = send(false, true);
        assertThat(plain.has("enable_thinking") || plain.has("chat_template_kwargs")).isFalse();
    }
}
