package com.hnp.privatechatbot.controller;

import com.hnp.privatechatbot.service.AppSettingService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doThrow;

/** Uses a real server, because MockMvc does not run the error dispatch. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ErrorPageTest {

    @Value("${local.server.port}") int port;
    @MockitoSpyBean AppSettingService settings;

    @Test
    void browsersGetAPersianPageAndScriptsGetJson() throws Exception {
        var page = send(request("/js/missing.js").header("Accept", "text/html"));
        assertThat(page.statusCode()).isEqualTo(404);
        assertThat(page.body()).contains("صفحه پیدا نشد", "dir=\"rtl\"").doesNotContain("Whitelabel", "Exception");
        assertThat(page.headers().firstValue("Content-Security-Policy")).isPresent();

        var json = send(request("/js/missing.js").header("Accept", "application/json"));
        assertThat(json.headers().firstValue("Content-Type").orElse("")).contains("json");
    }

    @Test
    void expiredFormIsExplained() throws Exception {
        var page = send(request("/login").header("Accept", "text/html").POST(HttpRequest.BodyPublishers.noBody()));
        assertThat(page.statusCode()).isEqualTo(403);
        assertThat(page.body()).contains("دسترسی ندارید", "آن را دوباره باز کنید");
    }

    /** The settings that every page reads are unavailable, so the error page must not need them. */
    @Test
    void failureOfTheDatabaseStillShowsThePageWithoutDetails() throws Exception {
        doThrow(new IllegalStateException("secret-host refused")).when(settings).brand();
        var page = send(request("/login").header("Accept", "text/html"));
        assertThat(page.statusCode()).isEqualTo(500);
        assertThat(page.body()).contains("خطایی در سامانه رخ داد", "زمان: ").doesNotContain("secret-host", "IllegalState");
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
    }

    private static HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
    }
}
