package com.hnp.privatechatbot.service;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import reactor.core.publisher.Flux;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/** Verify retry boundaries independently of HTTP, SQL and provider availability. */
class ChatStreamTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    @Test
    void whitespaceAndEmptyCompletionsStopAfterThreeAttempts() {
        var calls = new AtomicInteger();
        var result = ChatStream.recover(1L, () -> {
            calls.incrementAndGet();
            return Flux.just(" ", "\n");
        }, TIMEOUT).materialize().collectList().block(TIMEOUT);
        assertThat(calls.get()).isEqualTo(3);
        assertThat(result).hasSize(3);
        assertThat(result.get(0).get().nextAttempt()).isEqualTo(2);
        assertThat(result.get(1).get().nextAttempt()).isEqualTo(3);
        assertThat(ChatStream.classify(result.getLast().getThrowable())).isEqualTo(ChatStream.Failure.EMPTY);
    }

    @Test
    void retryableNetworkFailurePreservesSubsequentMarkdownIndentation() {
        var calls = new AtomicInteger();
        var result = ChatStream.recover(2L, () -> calls.incrementAndGet() == 1
                ? Flux.error(new IOException()) : Flux.just("  ", "test", " ", "data"), TIMEOUT)
                .collectList().block(TIMEOUT);
        assertThat(result).extracting(ChatStream.Event::text).containsExactly("", "  test", " ", "data");
        assertThat(calls.get()).isEqualTo(2);
    }

    @Test
    void cancellationDuringBackoffPreventsAnotherSubscription() {
        var calls = new AtomicInteger();
        var result = ChatStream.recover(3L, () -> {
            calls.incrementAndGet();
            return Flux.empty();
        }, TIMEOUT).take(1).blockLast(TIMEOUT);
        assertThat(result.nextAttempt()).isEqualTo(2);
        assertThat(calls.get()).isOne();
    }

    @Test
    void networkFailureAfterContentCannotDuplicateTheAnswer() {
        var calls = new AtomicInteger();
        var result = ChatStream.recover(4L, () -> {
            calls.incrementAndGet();
            return Flux.just("partial").concatWith(Flux.error(new IOException()));
        }, TIMEOUT).materialize().collectList().block(TIMEOUT);
        assertThat(result).hasSize(2);
        assertThat(result.getFirst().get().text()).isEqualTo("partial");
        assertThat(result.getLast().isOnError()).isTrue();
        assertThat(calls.get()).isOne();
    }

    @Test
    void explicitProviderStopsAreNeverRetriedEvenWithoutText() {
        for (String reason : List.of("length", "content_filter", "tool_calls")) {
            var calls = new AtomicInteger();
            var metadata = ChatGenerationMetadata.builder().finishReason(reason).build();
            var response = new ChatResponse(List.of(new Generation(new AssistantMessage(""), metadata)));
            var error = catchThrowable(() -> ChatStream.recover(5L, () -> {
                calls.incrementAndGet();
                return ChatStream.text(Flux.just(response), 1L);
            }, TIMEOUT).blockLast(TIMEOUT));
            assertThat(error).isNotNull();
            assertThat(ChatStream.classify(error)).isEqualTo(switch (reason) {
                case "length" -> ChatStream.Failure.TRUNCATED;
                case "content_filter" -> ChatStream.Failure.FILTERED;
                default -> ChatStream.Failure.TOOL_CALL;
            });
            assertThat(calls.get()).isOne();
        }
    }
}
