package com.hnp.privatechatbot.controller;

import com.hnp.privatechatbot.dto.ChatRequest;
import com.hnp.privatechatbot.dto.ChatResponse;
import com.hnp.privatechatbot.dto.RagCitationDto;
import com.hnp.privatechatbot.entity.ChatMessage;
import com.hnp.privatechatbot.entity.ChatSession;
import com.hnp.privatechatbot.entity.Permission;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.service.ChatService;
import com.hnp.privatechatbot.service.LlmService;
import com.hnp.privatechatbot.service.QuotaExceededException;
import com.hnp.privatechatbot.service.UserService;
import com.hnp.privatechatbot.util.ShamsiDateUtil;
import jakarta.annotation.PreDestroy;
import jakarta.validation.Valid;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.Disposable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * REST and Server-Sent Events (SSE) API consumed by the chat workspace frontend.
 *
 * <p>Endpoints:
 * <ul>
 *   <li>{@code POST /api/chat/stream} — Real-time token-by-token SSE streaming with instant cancellation support</li>
 *   <li>{@code POST /api/chat/send} — Synchronous JSON chat endpoint (backward-compatible)</li>
 *   <li>{@code POST /api/chat/session/new} — Creates an empty conversation session</li>
 *   <li>{@code PATCH /api/chat/session/{id}/rename} — Inline conversation rename</li>
 *   <li>{@code PATCH /api/chat/session/{id}/pin} — Pins or unpins a conversation</li>
 *   <li>{@code GET /api/chat/sessions/search} — Searches conversation titles and message history</li>
 *   <li>{@code GET /api/chat/session/{id}/export} — Exports a conversation as a UTF-8 Markdown file</li>
 *   <li>{@code DELETE /api/chat/session/{id}} — Deletes a conversation and its messages</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/chat")
@Slf4j
public class ChatApiController {

    private final ChatService chatService;
    private final UserService userService;
    private final LlmService llmService;
    private final ShamsiDateUtil shamsiDateUtil;

    /** Virtual-thread executor driving non-blocking SSE stream orchestration. */
    private final ExecutorService streamExecutor = Executors.newVirtualThreadPerTaskExecutor();

    @Value("${app.llm.read-timeout-seconds:300}")
    private int readTimeoutSeconds = 300;

    @Autowired
    public ChatApiController(ChatService chatService,
                             UserService userService,
                             LlmService llmService,
                             @Autowired(required = false) ShamsiDateUtil shamsiDateUtil) {
        this.chatService = chatService;
        this.userService = userService;
        this.llmService = llmService;
        this.shamsiDateUtil = shamsiDateUtil;
    }

    @PreDestroy
    public void shutdownExecutor() {
        streamExecutor.shutdownNow();
    }

    /**
     * Sends a user message synchronously and returns the complete LLM reply + RAG citations.
     */
    @PostMapping("/send")
    public ResponseEntity<ChatResponse> sendMessage(@Valid @RequestBody ChatRequest request,
                                                    @AuthenticationPrincipal UserDetails principal) {
        log.info("POST /api/chat/send: user={}, chatbotId={}, sessionId={}, messageLength={}",
                principal.getUsername(), request.getChatbotId(),
                request.getSessionId(), request.getMessage().length());
        try {
            User user = userService.findByUsername(principal.getUsername());
            ChatService.ChatResult result = request.getThinkingEnabled() == null
                    ? chatService.sendMessage(user, request.getChatbotId(), request.getSessionId(), request.getMessage())
                    : chatService.sendMessage(user, request.getChatbotId(), request.getSessionId(),
                            request.getMessage(), request.getThinkingEnabled());

            log.info("Chat response: user={}, sessionId={}, answerLength={}",
                    principal.getUsername(), result.sessionId(), result.answer().length());
            return ResponseEntity.ok(ChatResponse.success(
                    result.sessionId(), result.sessionTitle(), result.answer(), result.citations()));
        } catch (QuotaExceededException e) {
            log.info("Token quota exceeded in chat send: user={}, message={}", principal.getUsername(), e.getMessage());
            return ResponseEntity.status(429).body(ChatResponse.error(e.getMessage()));
        } catch (SecurityException e) {
            log.warn("Access denied in chat send: user={}, error={}", principal.getUsername(), e.getMessage());
            return ResponseEntity.status(403).body(ChatResponse.error(e.getMessage()));
        } catch (Exception e) {
            log.error("Error processing chat message: user={}, chatbotId={}, error={}",
                    principal.getUsername(), request.getChatbotId(), e.getMessage(), e);
            return ResponseEntity.internalServerError().body(ChatResponse.error(e.getMessage()));
        }
    }

    /**
     * Streams an LLM response token-by-token over Server-Sent Events ({@code text/event-stream}).
     *
     * <p>SSE event protocol:
     * <ol>
     *   <li>{@code event: meta} — {@code {"sessionId": 42, "sessionTitle": "..."}}</li>
     *   <li>{@code event: citations} — {@code {"citations": [...]}}</li>
     *   <li>{@code event: token} — {@code {"delta": "..."}} (emitted per streamed chunk)</li>
     *   <li>{@code event: done} — {@code {"sessionId": 42, "messageId": 105}}</li>
     *   <li>{@code event: error} — {@code {"errorMessage": "..."}}</li>
     * </ol>
     */
    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<?> streamMessage(@Valid @RequestBody ChatRequest request,
                                           @RequestParam(defaultValue = "false") boolean regenerate,
                                           @AuthenticationPrincipal UserDetails principal) {
        log.info("POST /api/chat/stream: user={}, chatbotId={}, sessionId={}, regenerate={}",
                principal.getUsername(), request.getChatbotId(), request.getSessionId(), regenerate);

        User user = userService.findByUsername(principal.getUsername());
        ChatService.PreparedTurn turn;
        try {
            turn = chatService.prepareStreamingTurn(
                    user, request.getChatbotId(), request.getSessionId(), request.getMessage(), regenerate);
        } catch (QuotaExceededException e) {
            log.info("Token quota exceeded in chat send: user={}, message={}", principal.getUsername(), e.getMessage());
            return ResponseEntity.status(429).body(ChatResponse.error(e.getMessage()));
        } catch (SecurityException e) {
            return ResponseEntity.status(403).body(ChatResponse.error(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ChatResponse.error(e.getMessage()));
        }

        boolean allowCitations = user != null
                && (user.hasRole("ROLE_ADMIN") || user.hasPermission(Permission.CHAT_VIEW_CITATIONS));
        Boolean effectiveThinkingOverride = (user != null
                && (user.hasRole("ROLE_ADMIN") || user.hasPermission(Permission.CHAT_THINKING_TOGGLE)))
                ? request.getThinkingEnabled()
                : null;

        long emitterTimeoutMs = Math.max(60_000L, (readTimeoutSeconds + 30L) * 1000L);
        SseEmitter emitter = new SseEmitter(emitterTimeoutMs);
        StringBuilder accumulated = new StringBuilder();
        AtomicBoolean finalized = new AtomicBoolean(false);
        AtomicBoolean clientDisconnected = new AtomicBoolean(false);
        AtomicReference<Disposable> subscriptionRef = new AtomicReference<>();
        AtomicReference<List<RagCitationDto>> citationsRef = new AtomicReference<>(Collections.emptyList());
        AtomicReference<Integer> promptTokensRef = new AtomicReference<>(1);

        Runnable cancelAndPersistPartial = () -> {
            clientDisconnected.set(true);
            Disposable sub = subscriptionRef.getAndSet(null);
            if (sub != null && !sub.isDisposed()) {
                sub.dispose();
            }
            if (finalized.compareAndSet(false, true)) {
                String partial = accumulated.toString();
                if (!partial.isBlank()) {
                    try {
                        chatService.finalizeStreamingTurn(
                                turn.sessionId(), user, partial, citationsRef.get(), promptTokensRef.get());
                        log.info("Saved partial streamed response after client abort: sessionId={}, chars={}",
                                turn.sessionId(), partial.length());
                    } catch (Exception ex) {
                        log.debug("Could not persist partial response on disconnect: {}", ex.getMessage());
                    }
                }
            }
        };

        emitter.onCompletion(cancelAndPersistPartial);
        emitter.onTimeout(() -> {
            cancelAndPersistPartial.run();
            emitter.complete();
        });
        emitter.onError(err -> cancelAndPersistPartial.run());

        streamExecutor.submit(() -> {
            try {
                // 1. Immediately send session metadata so the UI updates URL and sidebar
                sendSseEvent(emitter, "meta", Map.of(
                        "sessionId", turn.sessionId(),
                        "sessionTitle", turn.sessionTitle() != null ? turn.sessionTitle() : ""
                ));

                // 2. Retrieve RAG context & citations (fast no-op when ragEnabled == false)
                LlmService.RagRetrievalResult rag = llmService.retrieveRag(
                        turn.chatBot(), turn.history(), turn.userMessage());
                List<RagCitationDto> citations = rag != null ? rag.citations() : Collections.emptyList();
                citationsRef.set(citations);
                promptTokensRef.set(ChatService.estimatePromptTokens(turn.history(), turn.userMessage(), rag));

                if (allowCitations && !citations.isEmpty() && !clientDisconnected.get()) {
                    sendSseEvent(emitter, "citations", Map.of("citations", citations));
                }

                // 3. Subscribe to reactive LLM token stream
                Disposable disposable = llmService.streamChat(
                                turn.chatBot(), turn.history(), turn.userMessage(), rag, effectiveThinkingOverride)
                        .subscribe(
                                delta -> {
                                    if (clientDisconnected.get()) {
                                        return;
                                    }
                                    accumulated.append(delta);
                                    if (!sendSseEvent(emitter, "token", Map.of("delta", delta))) {
                                        cancelAndPersistPartial.run();
                                    }
                                },
                                err -> {
                                    if (clientDisconnected.get()) {
                                        return;
                                    }
                                    log.error("Streaming LLM error: sessionId={}, error={}",
                                            turn.sessionId(), err.getMessage(), err);
                                    if (finalized.compareAndSet(false, true) && !accumulated.isEmpty()) {
                                        try {
                                            chatService.finalizeStreamingTurn(
                                                    turn.sessionId(), user, accumulated.toString(),
                                                    citationsRef.get(), promptTokensRef.get());
                                        } catch (Exception ignored) {
                                        }
                                    }
                                    sendSseEvent(emitter, "error", Map.of(
                                            "errorMessage", err.getMessage() != null
                                                    ? err.getMessage()
                                                    : "خطا در دریافت جریان پاسخ از مدل"
                                    ));
                                    emitter.complete();
                                },
                                () -> {
                                    if (clientDisconnected.get()) {
                                        return;
                                    }
                                    Long messageId = null;
                                    if (finalized.compareAndSet(false, true)) {
                                        ChatMessage saved = chatService.finalizeStreamingTurn(
                                                turn.sessionId(), user, accumulated.toString(),
                                                citationsRef.get(), promptTokensRef.get());
                                        messageId = saved != null ? saved.getId() : null;
                                    }
                                    Map<String, Object> donePayload = new LinkedHashMap<>();
                                    donePayload.put("sessionId", turn.sessionId());
                                    donePayload.put("messageId", messageId);
                                    sendSseEvent(emitter, "done", donePayload);
                                    emitter.complete();
                                }
                        );
                subscriptionRef.set(disposable);
                if (clientDisconnected.get() && !disposable.isDisposed()) {
                    disposable.dispose();
                }
            } catch (Exception e) {
                log.error("Failed to start chat stream: sessionId={}, error={}", turn.sessionId(), e.getMessage(), e);
                sendSseEvent(emitter, "error", Map.of("errorMessage", "خطا در آغاز جریان پاسخ: " + e.getMessage()));
                emitter.complete();
            }
        });

        return ResponseEntity.ok()
                .contentType(MediaType.TEXT_EVENT_STREAM)
                .header(HttpHeaders.CACHE_CONTROL, "no-cache")
                .header("X-Accel-Buffering", "no")
                .body(emitter);
    }

    /** Creates an empty session without sending a message. */
    @PostMapping("/session/new")
    public ResponseEntity<ChatResponse> newSession(@RequestParam Long chatbotId,
                                                   @AuthenticationPrincipal UserDetails principal) {
        log.info("POST /api/chat/session/new: user={}, chatbotId={}", principal.getUsername(), chatbotId);
        try {
            User user = userService.findByUsername(principal.getUsername());
            var session = chatService.createSession(user, chatbotId);
            return ResponseEntity.ok(ChatResponse.success(session.getId(), session.getTitle(), null));
        } catch (Exception e) {
            log.error("Error creating session: user={}, chatbotId={}, error={}",
                    principal.getUsername(), chatbotId, e.getMessage(), e);
            return ResponseEntity.internalServerError().body(ChatResponse.error(e.getMessage()));
        }
    }

    /** Renames an existing conversation session owned by the authenticated user. */
    @PatchMapping("/session/{sessionId}/rename")
    public ResponseEntity<ChatResponse> renameSession(@PathVariable Long sessionId,
                                                      @RequestBody Map<String, String> body,
                                                      @AuthenticationPrincipal UserDetails principal) {
        try {
            User user = userService.findByUsername(principal.getUsername());
            String title = body != null ? body.get("title") : null;
            ChatSession updated = chatService.renameSession(sessionId, user, title);
            return ResponseEntity.ok(ChatResponse.success(updated.getId(), updated.getTitle(), null));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ChatResponse.error(e.getMessage()));
        }
    }

    /** Toggles pinned status on a conversation session owned by the authenticated user. */
    @PatchMapping("/session/{sessionId}/pin")
    public ResponseEntity<Map<String, Object>> togglePinSession(@PathVariable Long sessionId,
                                                                @AuthenticationPrincipal UserDetails principal) {
        User user = userService.findByUsername(principal.getUsername());
        ChatSession updated = chatService.togglePinSession(sessionId, user);
        return ResponseEntity.ok(Map.of(
                "success", true,
                "sessionId", updated.getId(),
                "pinned", updated.isPinned()
        ));
    }

    /** Searches conversation titles and message history for the authenticated user. */
    @GetMapping("/sessions/search")
    public ResponseEntity<List<ChatService.SessionSummaryDto>> searchSessions(
            @RequestParam(required = false) Long chatbotId,
            @RequestParam(defaultValue = "") String q,
            @AuthenticationPrincipal UserDetails principal) {
        User user = userService.findByUsername(principal.getUsername());
        return ResponseEntity.ok(chatService.searchSessions(user, chatbotId, q, shamsiDateUtil));
    }

    /** Exports a conversation session as a downloadable UTF-8 Markdown file. */
    @GetMapping("/session/{sessionId}/export")
    public ResponseEntity<byte[]> exportSession(@PathVariable Long sessionId,
                                                @AuthenticationPrincipal UserDetails principal) {
        User user = userService.findByUsername(principal.getUsername());
        String markdown = chatService.exportSessionMarkdown(sessionId, user, shamsiDateUtil);
        ContentDisposition disposition = ContentDisposition.attachment()
                .filename("conversation-" + sessionId + ".md", StandardCharsets.UTF_8)
                .build();
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
                .contentType(new MediaType("text", "markdown", StandardCharsets.UTF_8))
                .body(markdown.getBytes(StandardCharsets.UTF_8));
    }

    /** Deletes a chat session and all its messages. */
    @DeleteMapping("/session/{sessionId}")
    public ResponseEntity<Void> deleteSession(@PathVariable Long sessionId,
                                              @AuthenticationPrincipal UserDetails principal) {
        log.info("DELETE /api/chat/session/{}: user={}", sessionId, principal.getUsername());
        User user = userService.findByUsername(principal.getUsername());
        chatService.deleteSession(sessionId, user);
        return ResponseEntity.noContent().build();
    }

    private boolean sendSseEvent(SseEmitter emitter, String eventName, Object payload) {
        try {
            emitter.send(SseEmitter.event().name(eventName).data(payload, MediaType.APPLICATION_JSON));
            return true;
        } catch (IOException | IllegalStateException e) {
            log.debug("SSE client disconnected during '{}' event: {}", eventName, e.getMessage());
            return false;
        }
    }
}
