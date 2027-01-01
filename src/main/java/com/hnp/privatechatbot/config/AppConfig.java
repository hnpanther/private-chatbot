package com.hnp.privatechatbot.config;

import com.hnp.privatechatbot.util.LlmEndpoint;
import com.openai.client.OpenAIClientImpl;
import com.openai.core.ClientOptions;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.ollama.OllamaEmbeddingModel;
import org.springframework.ai.ollama.api.OllamaApi;
import org.springframework.ai.ollama.api.OllamaEmbeddingOptions;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiEmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingOptions;
import com.openai.core.Timeout;
import org.springframework.ai.openai.http.okhttp.OpenAiHttpClientBuilderCustomizer;
import org.springframework.ai.openai.http.okhttp.SpringAiOpenAiHttpClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.client.RestClient;

import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneId;

/**
 * General application beans.
 *
 * PasswordEncoder lives here (not in SecurityConfig) to break a circular dependency:
 *   SecurityConfig → UserService → PasswordEncoder → SecurityConfig
 *
 * ChatClient explicitly wires OpenAiChatModel to avoid ambiguity with an Ollama
 * ChatModel bean.  Ollama auto-configurations are excluded in application.properties;
 * per-chatbot Ollama clients are built programmatically in LlmService instead.
 *
 * EmbeddingModel is built manually to support two providers (OPENAI_COMPATIBLE / OLLAMA)
 * selected by the AI_EMBEDDING_PROVIDER env var.  The OpenAI path also handles the
 * "apikey <key>" Authorization scheme used by some OpenAI-compatible APIs.
 */
@Configuration
@EnableConfigurationProperties(AuthProperties.class)
@Slf4j
public class AppConfig {

    private final AuthProperties authProperties;

    public AppConfig(AuthProperties authProperties) {
        this.authProperties = authProperties;
    }

    @Value("${spring.ai.openai.base-url}")
    private String globalBaseUrl;

    @Value("${spring.ai.openai.api-key}")
    private String globalApiKey;

    @Value("${spring.ai.openai.chat.model}")
    private String globalChatModel;

    @Value("${spring.ai.openai.chat.max-completion-tokens:3000}")
    private int globalMaxTokens;

    @Value("${spring.ai.openai.chat.temperature:0.7}")
    private double globalTemperature;

    @Value("${spring.ai.ollama.base-url:http://localhost:11434}")
    private String globalOllamaBaseUrl;

    @Value("${spring.ai.ollama.chat.model:llama3}")
    private String globalOllamaModel;

    @Value("${spring.ai.openai.embedding.model}")
    private String embeddingModelName;

    @Value("${app.embedding.provider:OPENAI_COMPATIBLE}")
    private String embeddingProvider;

    @Value("${app.embedding.base-url:}")
    private String embeddingBaseUrl;

    @Value("${app.embedding.api-key:}")
    private String embeddingApiKey;

    @Value("${spring.ai.vectorstore.pgvector.dimensions:1024}")
    private int embeddingDimensions;

    /** Fixed-width embedding models may reject an explicit output dimension. */
    @Value("${app.embedding.send-dimensions:false}")
    private boolean sendEmbeddingDimensions;

    @Value("${app.llm.connect-timeout-seconds:15}")
    private int llmConnectTimeoutSeconds = 15;

    @Value("${app.llm.read-timeout-seconds:300}")
    private int llmReadTimeoutSeconds = 300;

    /** Fail unreachable endpoints quickly while allowing longer model generation. */
    public static Timeout openAiTimeout(int connectSeconds, int readSeconds) {
        Duration generation = Duration.ofSeconds(readSeconds);
        return Timeout.builder().connect(Duration.ofSeconds(connectSeconds))
                .read(generation).write(generation).request(generation).build();
    }

    /** Shared virtual-thread executor for OkHttp async streaming callbacks without non-daemon thread leaks. */
    private static final java.util.concurrent.ExecutorService SHARED_OPENAI_DISPATCHER =
            java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();

    /** Returns the shared virtual-thread executor for OpenAI-compatible HTTP dispatchers. */
    public static java.util.concurrent.ExecutorService sharedOpenAiDispatcher() {
        return SHARED_OPENAI_DISPATCHER;
    }

    /** Raises OkHttp concurrency ceilings on a built {@link SpringAiOpenAiHttpClient} for 100+ parallel users. */
    public static void tuneOpenAiDispatcher(SpringAiOpenAiHttpClient client) {
        if (client != null && client.getOkHttpClient() != null) {
            okhttp3.Dispatcher dispatcher = client.getOkHttpClient().dispatcher();
            dispatcher.setMaxRequests(256);
            dispatcher.setMaxRequestsPerHost(256);
        }
    }

    /** Apply timeouts, high-concurrency pool limits, proxy bypass, and Authorization scheme to global chat client. */
    @Bean
    public OpenAiHttpClientBuilderCustomizer openAiHttpClient() {
        String header = LlmEndpoint.authorization(globalApiKey).header();
        return builder -> builder.timeout(openAiTimeout(llmConnectTimeoutSeconds, llmReadTimeoutSeconds))
                .maxIdleConnections(128)
                .keepAliveDuration(Duration.ofMinutes(5))
                .proxy(java.net.Proxy.NO_PROXY)
                .dispatcherExecutorService(SHARED_OPENAI_DISPATCHER)
                // The SDK always adds "Bearer", also in front of a key that already has a scheme.
                .interceptor(chain -> chain.proceed(chain.request().newBuilder().header("Authorization", header).build()));
    }

    /** Raises the auto-configured global OkHttp Dispatcher ceiling above OkHttp's default 64 concurrent calls. */
    @Bean
    public static org.springframework.beans.factory.config.BeanPostProcessor openAiDispatcherTuner() {
        return new org.springframework.beans.factory.config.BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String beanName) {
                if (bean instanceof SpringAiOpenAiHttpClient httpClient) {
                    tuneOpenAiDispatcher(httpClient);
                }
                return bean;
            }
        };
    }

    @PostConstruct
    public void logStartupConfig() {
        log.info("=== Chat configuration ===");
        log.info("  Global provider : OPENAI_COMPATIBLE");
        log.info("  Base URL        : {}", globalBaseUrl);
        log.info("  API key         : {}", maskKey(globalApiKey));
        log.info("  Model           : {}", globalChatModel);
        log.info("  Max tokens      : {}", globalMaxTokens);
        log.info("  Temperature     : {}", globalTemperature);
        log.info("  Ollama base URL : {}", globalOllamaBaseUrl);
        log.info("  Ollama model    : {}", globalOllamaModel);

        log.info("=== Embedding configuration ===");
        log.info("  Provider        : {}", embeddingProvider.toUpperCase());
        if ("OLLAMA".equalsIgnoreCase(embeddingProvider.trim())) {
            String url = nonBlank(embeddingBaseUrl, globalOllamaBaseUrl);
            log.info("  Base URL        : {}", url);
            log.info("  Model           : {}", embeddingModelName);
        } else {
            String url = nonBlank(embeddingBaseUrl, globalBaseUrl);
            String key = nonBlank(embeddingApiKey, globalApiKey);
            log.info("  Base URL        : {}", url);
            log.info("  API key         : {}", maskKey(key));
            log.info("  Model           : {}", embeddingModelName);
        }
        log.info("  Vector dimensions: {}", embeddingDimensions);

        log.info("=== Authentication configuration ===");
        log.info("  AD enabled      : {}", authProperties.ldap().activedirectory().enabled());
        if (authProperties.ldap().activedirectory().enabled()) {
            log.info("  AD domain       : {}", authProperties.ldap().activedirectory().domain());
            log.info("  AD servers      : {}", authProperties.ldap().activedirectory().url());
        }
        log.info("  Lockout policy  : {} failed attempts -> {} min lock",
                authProperties.lockout().maxFailedAttempts(),
                authProperties.lockout().lockMinutes());
    }

    /** Shows only the prefix and first 6 chars of the key — enough to identify it, not enough to leak it. */
    private String maskKey(String key) {
        if (key == null || key.isBlank()) return "(not set)";
        if (key.startsWith("apikey ")) {
            String bare = key.substring(7);
            return "apikey " + (bare.length() > 6 ? bare.substring(0, 6) + "***" : "***");
        }
        if (key.startsWith("Bearer ")) {
            String bare = key.substring(7);
            return "Bearer " + (bare.length() > 6 ? bare.substring(0, 6) + "***" : "***");
        }
        return key.length() > 6 ? key.substring(0, 6) + "***" : "***";
    }

    /** Application wall-clock bean used for deterministic lockout timing and tests. */
    @Bean
    public Clock clock(@Value("${app.time-zone:Asia/Tehran}") String timeZone) {
        return Clock.system(ZoneId.of(timeZone));
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public ChatClient chatClient(OpenAiChatModel openAiChatModel) {
        return ChatClient.builder(openAiChatModel).build();
    }

    /**
     * Builds the global EmbeddingModel based on AI_EMBEDDING_PROVIDER:
     *   OPENAI_COMPATIBLE (default) — supports apikey/Bearer header + separate base URL
     *   OLLAMA                      — connects to the Ollama /api/embed endpoint
     */
    @Bean
    @Primary
    public EmbeddingModel embeddingModel() {
        if ("OLLAMA".equalsIgnoreCase(embeddingProvider.trim())) {
            return buildOllamaEmbeddingModel();
        }
        return buildOpenAiEmbeddingModel();
    }

    private EmbeddingModel buildOpenAiEmbeddingModel() {
        String baseUrl = nonBlank(embeddingBaseUrl, globalBaseUrl);
        // Never silently forward the chat API key to a distinct embedding server origin (A10).
        boolean separateHost = embeddingBaseUrl != null && !embeddingBaseUrl.isBlank()
                && !sameOrigin(embeddingBaseUrl, globalBaseUrl);
        String storedKey = (embeddingApiKey != null && !embeddingApiKey.isBlank())
                ? embeddingApiKey
                : (separateHost ? "no-key" : globalApiKey);

        LlmEndpoint.Authorization auth = LlmEndpoint.authorization(storedKey);

        SpringAiOpenAiHttpClient httpClient = SpringAiOpenAiHttpClient.builder()
                .timeout(openAiTimeout(llmConnectTimeoutSeconds, llmReadTimeoutSeconds))
                .maxIdleConnections(128)
                .keepAliveDuration(Duration.ofMinutes(5))
                .proxy(java.net.Proxy.NO_PROXY)
                .dispatcherExecutorService(SHARED_OPENAI_DISPATCHER)
                .interceptor(chain -> {
                    okhttp3.Request req = chain.request().newBuilder()
                            .header("Authorization", auth.header())
                            .build();
                    return chain.proceed(req);
                })
                .build();
        tuneOpenAiDispatcher(httpClient);

        ClientOptions clientOptions = ClientOptions.builder()
                .httpClient(httpClient)
                .baseUrl(baseUrl)
                .apiKey(auth.key())
                .build();

        OpenAIClientImpl impl = new OpenAIClientImpl(clientOptions);

        var options = OpenAiEmbeddingOptions.builder().model(embeddingModelName);
        if (sendEmbeddingDimensions) {
            options.dimensions(embeddingDimensions);
        }
        return OpenAiEmbeddingModel.builder()
                .openAiClient(impl)
                .options(options.build())
                .build();
    }

    /** True only when two URLs share scheme, host, and effective port (prevents cross-origin key leakage, A10). */
    private static boolean sameOrigin(String leftUrl, String rightUrl) {
        if (leftUrl == null || leftUrl.isBlank() || rightUrl == null || rightUrl.isBlank()) {
            return false;
        }
        try {
            java.net.URI a = java.net.URI.create(leftUrl.trim());
            java.net.URI b = java.net.URI.create(rightUrl.trim());
            if (a.getScheme() == null || b.getScheme() == null || a.getHost() == null || b.getHost() == null) {
                return false;
            }
            int portA = a.getPort() > 0 ? a.getPort() : ("https".equalsIgnoreCase(a.getScheme()) ? 443 : 80);
            int portB = b.getPort() > 0 ? b.getPort() : ("https".equalsIgnoreCase(b.getScheme()) ? 443 : 80);
            return a.getScheme().equalsIgnoreCase(b.getScheme())
                    && a.getHost().equalsIgnoreCase(b.getHost())
                    && portA == portB;
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    // AI_EMBEDDING_BASE_URL falls back to OLLAMA_BASE_URL; model comes from AI_EMBEDDING_MODEL
    private EmbeddingModel buildOllamaEmbeddingModel() {
        String baseUrl = LlmEndpoint.ollamaBaseUrl(nonBlank(embeddingBaseUrl, globalOllamaBaseUrl));

        HttpClient jdkHttpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(llmConnectTimeoutSeconds))
                .build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(jdkHttpClient);
        requestFactory.setReadTimeout(Duration.ofSeconds(llmReadTimeoutSeconds));

        OllamaApi ollamaApi = OllamaApi.builder()
                .baseUrl(baseUrl)
                .restClientBuilder(RestClient.builder().requestFactory(requestFactory))
                .build();

        return OllamaEmbeddingModel.builder()
                .ollamaApi(ollamaApi)
                .options(OllamaEmbeddingOptions.builder()
                        .model(embeddingModelName)
                        .build())
                .build();
    }

    private String nonBlank(String value, String fallback) {
        return (value != null && !value.isBlank()) ? value : fallback;
    }
}
