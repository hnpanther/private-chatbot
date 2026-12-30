package com.hnp.privatechatbot.service;

import com.openai.errors.OpenAIServiceException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.metadata.FinishReasonCategory;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.web.client.RestClientResponseException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/** Per-subscription streaming policy. No prompt, response body or credentials enter diagnostics. */
@Slf4j
public final class ChatStream {
    private static final int MAX_ATTEMPTS = 3;
    private static final long INITIAL_DELAY_MS = 500;
    private static final int REPETITION_WINDOW = 400;

    private ChatStream() {}

    /** A retry notice is separate from generated text and never enters history. */
    public record Event(String text, int nextAttempt) {}

    /** Stable outcomes shared by the retry policy and SSE error translation. */
    public enum Failure { EMPTY, TRUNCATED, FILTERED, TOOL_CALL, TIMEOUT, TRANSIENT, PROVIDER }

    /** Preserve terminal model reasons even when the last response carries no text. */
    private static final class ModelFailure extends RuntimeException {
        private final Failure reason;

        private ModelFailure(Failure reason) {
            super("Model stream ended with " + reason);
            this.reason = reason;
        }
    }

    /** Consume Spring AI metadata before mapping provider events to text deltas. */
    static Flux<String> text(Flux<ChatResponse> responses, Long botId) {
        return Flux.defer(() -> {
            var metrics = new Metrics();
            return responses.<String>handle((response, sink) -> {
                var usage = response.getMetadata().getUsage();
                if (usage != null && usage.getCompletionTokens() != null && usage.getCompletionTokens() > 0) {
                    metrics.tokens = usage.getCompletionTokens();
                }
                var generation = response.getResult();
                if (generation == null) return;
                String reason = generation.getMetadata().getFinishReason();
                if (reason != null && !reason.isBlank()) {
                    metrics.finish = reason.matches("[a-zA-Z0-9_-]{1,48}") ? reason : "other";
                    metrics.category = generation.getMetadata().getFinishReasonCategory();
                }
                String delta = generation.getOutput().getText();
                if (delta != null && !delta.isEmpty()) sink.next(delta);
            }).takeWhile(metrics::accept)
              .concatWith(Flux.defer(metrics::terminal))
              .doFinally(signal -> log.info("Model stream: botId={}, signal={}, finish={}, firstTextMs={}, elapsedMs={}, chunks={}, completionTokens={}",
                      botId, signal, metrics.finish, metrics.firstTextMs, metrics.elapsed(), metrics.chunks, metrics.tokens));
        });
    }

    /** Mutable fields belong to one serialized provider subscription, never to the shared client. */
    private static final class Metrics {
        private final long started = System.nanoTime();
        private final StringBuilder tail = new StringBuilder();
        private String finish = "unknown";
        private FinishReasonCategory category = FinishReasonCategory.UNSPECIFIED;
        private long firstTextMs = -1;
        private int chunks;
        private Integer tokens;

        private long elapsed() {
            return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        }

        /** Retain the existing repetition guard while measuring visible output and recording failure category (A12). */
        private boolean accept(String delta) {
            tail.append(delta);
            if (tail.length() > REPETITION_WINDOW) tail.delete(0, tail.length() - REPETITION_WINDOW);
            if (LlmService.hasDegenerateTailRepetition(tail)) {
                finish = "repetition_guard";
                category = FinishReasonCategory.TRUNCATED;
                return false;
            }
            if (firstTextMs < 0 && !delta.isBlank()) firstTextMs = elapsed();
            chunks++;
            return true;
        }

        /** Emit terminal errors after any final text, so partial content remains recoverable. */
        private Flux<String> terminal() {
            return switch (category) {
                case TRUNCATED -> Flux.error(new ModelFailure(Failure.TRUNCATED));
                case FILTERED -> Flux.error(new ModelFailure(Failure.FILTERED));
                case TOOL_CALL -> Flux.error(new ModelFailure(Failure.TOOL_CALL));
                default -> Flux.empty();
            };
        }
    }

    /** Limit retries to empty or temporary failures before the first visible delta. */
    public static Flux<Event> recover(Long sessionId, Supplier<Flux<String>> source, Duration timeout) {
        return attempt(sessionId, source, timeout, 1);
    }

    /** Each retry creates a fresh provider request while retaining the same prepared turn and RAG result. */
    private static Flux<Event> attempt(Long sessionId, Supplier<Flux<String>> source, Duration timeout, int number) {
        return Flux.defer(() -> {
            var output = new Output();
            return Flux.defer(source)
                    .<Event>handle((delta, sink) -> {
                        if (!output.started && delta.isBlank()) {
                            // Bound leading whitespace and preserve indentation for valid Markdown.
                            if (output.prefix.length() + delta.length() <= 4096) output.prefix.append(delta);
                            return;
                        }
                        String text = output.started ? delta : output.prefix + delta;
                        output.started = true;
                        sink.next(new Event(text, 0));
                    })
                    .timeout(timeout)
                    .switchIfEmpty(Flux.error(new ModelFailure(Failure.EMPTY)))
                    .onErrorResume(error -> {
                        Failure reason = classify(error);
                        boolean retry = !output.started && number < MAX_ATTEMPTS &&
                                (reason == Failure.EMPTY || reason == Failure.TRANSIENT || reason == Failure.TIMEOUT);
                        log.warn("Chat attempt: sessionId={}, attempt={}, reason={}, exception={}, partial={}, retry={}",
                                sessionId, number, reason, error.getClass().getSimpleName(), output.started, retry);
                        if (!retry) return Flux.error(error);
                        Duration delay = Duration.ofMillis(INITIAL_DELAY_MS << (number - 1));
                        return Flux.just(new Event("", number + 1)).concatWith(
                                Mono.delay(delay).publishOn(reactor.core.scheduler.Schedulers.boundedElastic())
                                        .thenMany(attempt(sessionId, source, timeout, number + 1)));
                    });
        });
    }

    /** Delay whitespace-only replies until there is text worth emitting. */
    private static final class Output {
        private final StringBuilder prefix = new StringBuilder();
        private boolean started;
    }

    /** Never replay authentication, validation or quota errors, including wrapped HTTP failures. */
    public static Failure classify(Throwable error) {
        Failure fallback = Failure.PROVIDER;
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof ModelFailure failure) return failure.reason;
            if (cause instanceof OpenAIServiceException api) return status(api.statusCode());
            if (cause instanceof RestClientResponseException http) return status(http.getStatusCode().value());
            if (cause instanceof TimeoutException || cause instanceof java.net.SocketTimeoutException) {
                fallback = Failure.TIMEOUT;
            } else if (cause instanceof IOException && fallback == Failure.PROVIDER) {
                fallback = Failure.TRANSIENT;
            }
        }
        return fallback;
    }

    private static Failure status(int status) {
        return switch (status) {
            case 408, 504 -> Failure.TIMEOUT;
            case 500, 502, 503 -> Failure.TRANSIENT;
            default -> Failure.PROVIDER;
        };
    }
}
