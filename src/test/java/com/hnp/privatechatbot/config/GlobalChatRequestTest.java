package com.hnp.privatechatbot.config;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration;
import org.springframework.ai.model.tool.autoconfigure.ToolCallingAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.LinkedBlockingQueue;

import static org.assertj.core.api.Assertions.assertThat;

/** The auto-configured global client must send the same Authorization header as the per-chatbot clients. */
class GlobalChatRequestTest {

    @ParameterizedTest
    @CsvSource({"plain-test,Bearer plain-test", "apikey test-only,apikey test-only", "Bearer test-only,Bearer test-only"})
    void keepsTheStoredAuthorizationScheme(String key, String expected) throws Exception {
        var headers = new LinkedBlockingQueue<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                headers.add(String.join("|", exchange.getRequestHeaders().get("Authorization")));
                boolean stream = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)
                        .contains("\"stream\":true");
                String body = "{\"id\":\"t\",\"model\":\"m\",\"created\":1,\"object\":\"chat.completion" + (stream ? ".chunk" : "")
                        + "\",\"choices\":[{\"index\":0,\"" + (stream ? "delta" : "message")
                        + "\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}";
                if (stream) body = "data: " + body + "\n\ndata: [DONE]\n\n";
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", stream ? "text/event-stream" : "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try {
            new ApplicationContextRunner()
                    .withConfiguration(AutoConfigurations.of(ToolCallingAutoConfiguration.class, OpenAiChatAutoConfiguration.class))
                    .withUserConfiguration(AppConfig.class)
                    .withPropertyValues("spring.ai.openai.base-url=http://127.0.0.1:" + server.getAddress().getPort() + "/v1",
                            "spring.ai.openai.api-key=" + key, "spring.ai.openai.chat.model=m",
                            "spring.ai.openai.embedding.model=e", "app.auth.lockout.max-failed-attempts=5",
                            "app.auth.lockout.lock-minutes=15", "app.auth.ldap.activedirectory.enabled=false")
                    .run(context -> {
                        var client = context.getBean(ChatClient.class);
                        assertThat(client.prompt("hi").call().content()).isEqualTo("ok");
                        assertThat(client.prompt("hi").stream().content().collectList().block()).containsExactly("ok");
                    });
            assertThat(headers).hasSize(2).containsOnly(expected);
        } finally {
            server.stop(0);
        }
    }
}
