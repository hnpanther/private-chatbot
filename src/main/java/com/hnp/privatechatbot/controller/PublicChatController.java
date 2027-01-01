package com.hnp.privatechatbot.controller;

import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.service.AppSettingService;
import com.hnp.privatechatbot.service.ChatStream;
import com.hnp.privatechatbot.service.LlmService;
import com.hnp.privatechatbot.service.PublicChatService;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.publisher.Sinks;

import java.io.IOException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Isolated MVC and REST/SSE endpoints for unauthenticated public chatbots ({@code /public/chat/{slug}}).
 *
 * <p>Deliberately separated from internal {@link ChatController} and {@link ChatApiController} so
 * anonymous visitors can never list internal chatbots, touch user sessions, upload attachments,
 * invoke database reports, or bypass public rate/token quotas.
 */
@Controller
@RequiredArgsConstructor
@Slf4j
public class PublicChatController {

    private static final int TOKEN_PREFETCH = 8;

    private final PublicChatService publicChatService;
    private final AppSettingService appSettingService;
    private final LlmService llmService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.hnp.privatechatbot.service.GuardrailService guardrailService;

    private final ExecutorService streamExecutor = Executors.newVirtualThreadPerTaskExecutor();

    @Value("${app.llm.read-timeout-seconds:300}")
    private int readTimeoutSeconds = 300;

    @PreDestroy
    public void shutdownExecutor() {
        streamExecutor.shutdownNow();
    }

    /** Renders the standalone public chat page for an active published chatbot slug. */
    @GetMapping("/public/chat/{slug}")
    public String publicChatPage(@PathVariable String slug, HttpServletRequest request, Model model) {
        ChatBot bot;
        try {
            bot = publicChatService.resolveActivePublicBot(slug);
        } catch (PublicChatService.PublicChatException ex) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, ex.getMessage());
        }
        // Opening the page creates no session. The first accepted message does.
        HttpSession session = request.getSession(false);
        AppSettingService.PublicChatSettings settings = appSettingService.getPublicChatSettings();
        int maxMessageChars = (bot.getPublicMaxMessageChars() != null && bot.getPublicMaxMessageChars() >= 100)
                ? Math.min(bot.getPublicMaxMessageChars(), 20_000)
                : settings.maxMessageChars();

        model.addAttribute("bot", bot);
        model.addAttribute("slug", bot.getPublicSlug());
        model.addAttribute("maxMessageChars", maxMessageChars);
        model.addAttribute("usage", publicChatService.currentSessionUsage(bot, session == null ? null : session.getId()));
        return "public/chat";
    }

    /** Synchronous JSON chat endpoint for a public chatbot. */
    @PostMapping("/api/public/chat/{slug}/send")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> sendPublicMessage(@PathVariable String slug,
                                                                 @RequestBody(required = false) Map<String, String> body,
                                                                 HttpServletRequest request) {
        String message = body != null ? body.get("message") : null;
        try {
            PublicChatService.SyncReply reply = publicChatService.sendSync(
                    slug, () -> request.getSession(true).getId(), request.getRemoteAddr(), message);
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("success", true);
            resp.put("answer", reply.answer());
            resp.put("citations", reply.citations());
            resp.put("usage", reply.usage());
            return ResponseEntity.ok(resp);
        } catch (PublicChatService.PublicChatException ex) {
            return ResponseEntity.status(ex.status())
                    .body(Map.of("success", false, "errorMessage", ex.getMessage()));
        } catch (Exception ex) {
            log.error("Public chat sync error: slug={}, error={}", slug, ex.getMessage());
            return ResponseEntity.internalServerError()
                    .body(Map.of("success", false, "errorMessage", "پاسخ‌گویی در حال حاضر با خطا مواجه شد."));
        }
    }

    /** Streams tokens in real time for a public chatbot over SSE ({@code text/event-stream}). */
    @PostMapping(value = "/api/public/chat/{slug}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @ResponseBody
    public ResponseEntity<?> streamPublicMessage(@PathVariable String slug,
                                                 @RequestBody(required = false) Map<String, String> body,
                                                 HttpServletRequest request) {
        String message = body != null ? body.get("message") : null;
        PublicChatService.PreparedPublicTurn turn;
        try {
            turn = publicChatService.prepareTurn(slug, () -> request.getSession(true).getId(), request.getRemoteAddr(), message);
        } catch (PublicChatService.PublicChatException ex) {
            return ResponseEntity.status(ex.status())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("success", false, "errorMessage", ex.getMessage()));
        }

        boolean submitted = false;
        try {
            SseEmitter emitter = new SseEmitter(Math.max(60_000L, (readTimeoutSeconds + 30L) * 1000L));
            Sinks.Empty<Void> stop = Sinks.empty();
            emitter.onCompletion(stop::tryEmitEmpty);
            emitter.onTimeout(stop::tryEmitEmpty);
            emitter.onError(err -> stop.tryEmitEmpty());

            streamExecutor.execute(() -> {
                try (PublicChatService.PublicSlot ignored = turn.slot()) {
                    writePublicStream(emitter, stop, turn);
                } catch (Exception ex) {
                    log.error("Public streaming turn failed: chatbotId={}, error={}",
                            turn.chatBot().getId(), ex.getMessage());
                    sendSseEvent(emitter, "error", Map.of("errorMessage", "دریافت پاسخ با خطا مواجه شد."));
                } finally {
                    emitter.complete();
                }
            });
            submitted = true;
            return ResponseEntity.ok()
                    .contentType(MediaType.TEXT_EVENT_STREAM)
                    .header(HttpHeaders.CACHE_CONTROL, "no-cache")
                    .header("X-Accel-Buffering", "no")
                    .body(emitter);
        } finally {
            if (!submitted) {
                turn.slot().close();
            }
        }
    }

    /** Clears ephemeral conversation history for the current anonymous session (preserves token tally). */
    @PostMapping("/api/public/chat/{slug}/reset")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> resetPublicSession(@PathVariable String slug,
                                                                  HttpServletRequest request) {
        try {
            ChatBot bot = publicChatService.resolveActivePublicBot(slug);
            HttpSession session = request.getSession(false);
            if (session != null) {
                publicChatService.resetSessionHistory(bot, session.getId());
            }
            PublicChatService.SessionUsageView usage = session != null
                    ? publicChatService.currentSessionUsage(bot, session.getId())
                    : new PublicChatService.SessionUsageView(0L, 0L, -1L);
            return ResponseEntity.ok(Map.of("success", true, "usage", usage));
        } catch (PublicChatService.PublicChatException ex) {
            return ResponseEntity.status(ex.status())
                    .body(Map.of("success", false, "errorMessage", ex.getMessage()));
        }
    }

    private void writePublicStream(SseEmitter emitter, Sinks.Empty<Void> stop,
                                   PublicChatService.PreparedPublicTurn turn) {
        if (turn.questionGuardrail() != null && turn.questionGuardrail().blocked()) {
            String refusal = turn.questionGuardrail().responseMessage();
            sendSseEvent(emitter, "token", Map.of("delta", refusal));
            PublicChatService.SessionUsageView usage = publicChatService.recordCompletedTurn(turn, refusal);
            sendSseEvent(emitter, "usage", usage);
            sendSseEvent(emitter, "done", Map.of("usage", usage));
            return;
        }
        if (!turn.publicCitations().isEmpty()
                && !sendSseEvent(emitter, "citations", Map.of("citations", turn.publicCitations()))) {
            return;
        }
        boolean bufferForGuardrails = guardrailService != null && guardrailService.hasEnforcedAnswerRules(null, turn.chatBot());
        StringBuilder answer = new StringBuilder();
        boolean failed = false;
        boolean connected = true;
        try (var tokens = ChatStream.recover(turn.chatBot().getId(),
                        () -> llmService.publicStreamChat(
                                turn.chatBot(), turn.history(), turn.userMessage(), turn.rag(), turn.maxOutputTokens()),
                        Duration.ofSeconds(readTimeoutSeconds))
                .takeUntilOther(stop.asMono())
                .materialize()
                .toStream(TOKEN_PREFETCH)) {
            var it = tokens.iterator();
            while (it.hasNext()) {
                var signal = it.next();
                if (signal.isOnError()) {
                    failed = true;
                    break;
                }
                if (signal.isOnComplete()) {
                    break;
                }
                var event = signal.get();
                if (event.nextAttempt() > 0) {
                    continue;
                }
                String delta = event.text();
                answer.append(delta);
                if (!bufferForGuardrails && !sendSseEvent(emitter, "token", Map.of("delta", delta))) {
                    connected = false;
                    break;
                }
            }
        } catch (RuntimeException ex) {
            failed = true;
            log.warn("Public stream error: chatbotId={}, error={}", turn.chatBot().getId(), ex.getMessage());
        }

        String finalAnswer = answer.toString();
        if (!finalAnswer.isEmpty() && guardrailService != null) {
            var aEval = guardrailService.evaluateAnswer(null, turn.chatBot(), finalAnswer);
            if (aEval.blocked() || aEval.redacted()) {
                finalAnswer = aEval.transformedText();
            }
            if (bufferForGuardrails && connected) {
                connected = sendSseEvent(emitter, "token", Map.of("delta", finalAnswer));
            }
        } else if (bufferForGuardrails && !finalAnswer.isEmpty() && connected) {
            connected = sendSseEvent(emitter, "token", Map.of("delta", finalAnswer));
        }

        PublicChatService.SessionUsageView usage = publicChatService.recordCompletedTurn(turn, finalAnswer);
        if (!connected) {
            return;
        }
        sendSseEvent(emitter, "usage", usage);
        if (failed || finalAnswer.isEmpty()) {
            sendSseEvent(emitter, "error", Map.of("errorMessage", "پاسخ کاملی از مدل دریافت نشد. لطفاً دوباره تلاش کنید."));
            return;
        }
        sendSseEvent(emitter, "done", Map.of("usage", usage));
    }

    private boolean sendSseEvent(SseEmitter emitter, String eventName, Object payload) {
        try {
            emitter.send(SseEmitter.event().name(eventName).data(payload, MediaType.APPLICATION_JSON));
            return true;
        } catch (IOException | IllegalStateException e) {
            return false;
        }
    }
}
