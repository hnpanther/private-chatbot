package com.hnp.privatechatbot.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.util.ReflectionTestUtils.setField;

/** Verify the actual SDK request with an isolated loopback endpoint and a synthetic key. */
class EmbeddingRequestTest {

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void onlyRequestOutputResizingWhenEnabled(boolean resize) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var request = new AtomicReference<String>();
        var authorization = new AtomicReference<String>();
        server.createContext("/v1/embeddings", exchange -> {
            try (exchange) {
                authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
                request.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                byte[] response = """
                        {"object":"list","model":"Bge-m3","data":[{"index":0,"object":"embedding","embedding":[0.1,0.2]}],
                         "usage":{"prompt_tokens":1,"total_tokens":1}}
                        """.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.start();
        try {
            var config = new AppConfig(new AuthProperties(null, null));
            setField(config, "embeddingProvider", "OPENAI_COMPATIBLE");
            setField(config, "embeddingBaseUrl", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
            setField(config, "embeddingApiKey", "apikey test-only");
            setField(config, "embeddingModelName", "Bge-m3");
            setField(config, "embeddingDimensions", 2);
            if (resize) setField(config, "sendEmbeddingDimensions", true);
            assertThat(config.embeddingModel().embed("sample")).hasSize(2);
            assertThat(authorization.get()).isEqualTo("apikey test-only");
            var body = new ObjectMapper().readTree(request.get());
            assertThat(body.path("model").asText()).isEqualTo("Bge-m3");
            assertThat(body.path("input").path(0).asText()).isEqualTo("sample");
            assertThat(body.has("dimensions")).isEqualTo(resize);
            if (resize) assertThat(body.path("dimensions").asInt()).isEqualTo(2);
            assertThat(body.has("messages")).isFalse();
        } finally {
            server.stop(0);
        }
    }
}
