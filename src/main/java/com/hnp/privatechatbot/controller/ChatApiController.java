package com.hnp.privatechatbot.controller;

import com.hnp.privatechatbot.dto.ChatRequest;
import com.hnp.privatechatbot.dto.ChatResponse;
import com.hnp.privatechatbot.dto.RagCitationDto;
import com.hnp.privatechatbot.entity.ChatMessage;
import com.hnp.privatechatbot.entity.ChatSession;
import com.hnp.privatechatbot.entity.Permission;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.service.AttachmentTooLargeException;
import com.hnp.privatechatbot.service.ChatAttachmentService;
import com.hnp.privatechatbot.service.ChatCapacity;
import com.hnp.privatechatbot.service.ChatStream;
import com.hnp.privatechatbot.service.ChatbotAccessService;
import com.hnp.privatechatbot.service.RichReply;
import com.hnp.privatechatbot.service.ChatService;
import com.hnp.privatechatbot.service.LlmService;
import com.hnp.privatechatbot.service.QuotaExceededException;
import com.hnp.privatechatbot.service.SpreadsheetAnalysisService;
import com.hnp.privatechatbot.service.UserService;
import com.hnp.privatechatbot.service.WholeDocumentReader;
import com.hnp.privatechatbot.util.ShamsiDateUtil;
import jakarta.annotation.PreDestroy;
import jakarta.validation.Valid;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.content.Media;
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
import reactor.core.publisher.Sinks;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;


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
 *   <li>{@code GET /api/chat/message/{id}/export} — Downloads one saved reply as PDF or one table as XLSX</li>
 *   <li>{@code GET /api/chat/analysis/reports/{id}/export} — Downloads a workbook or PDF built from one stored calculation</li>
 *   <li>{@code GET|POST /api/chat/analysis/reports/{id}/retry} — Renders one failed format again from that same calculation</li>
 *   <li>{@code DELETE /api/chat/session/{id}} — Deletes a conversation and its messages</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/chat")
@Slf4j
public class ChatApiController {

    private static final int TOKEN_PREFETCH = 8;
    /** Text for unexpected failures. The cause can name internal addresses, so only the log contains it. */
    private static final String FAILED = "پاسخ‌گویی با خطا روبه‌رو شد. کمی بعد دوباره تلاش کنید.";

    private final ChatCapacity capacity;
    private final ChatService chatService;
    private final UserService userService;
    private final LlmService llmService;
    private final ChatAttachmentService chatAttachmentService;
    private final ShamsiDateUtil shamsiDateUtil;
    private SpreadsheetAnalysisService spreadsheetAnalysisService;
    @Autowired(required = false)
    private ChatbotAccessService chatbotAccessService;
    @Autowired(required = false)
    private com.hnp.privatechatbot.service.GuardrailService guardrailService;
    @Autowired(required = false)
    private com.hnp.privatechatbot.service.PromptTemplateService promptTemplateService;

    /** Virtual-thread executor driving non-blocking SSE stream orchestration. */
    private final ExecutorService streamExecutor = Executors.newVirtualThreadPerTaskExecutor();

    @Value("${app.llm.read-timeout-seconds:300}")
    private int readTimeoutSeconds = 300;

    /** A long document is read before the answer starts, so the connection stays open for longer. */
    @Value("${app.rag.whole-document-seconds:180}")
    private int wholeDocumentSeconds = 180;

    @Autowired
    public ChatApiController(ChatCapacity capacity,
                             ChatService chatService,
                             UserService userService,
                             LlmService llmService,
                             ChatAttachmentService chatAttachmentService,
                             @Autowired(required = false) ShamsiDateUtil shamsiDateUtil) {
        this.capacity = capacity;
        this.chatService = chatService;
        this.userService = userService;
        this.llmService = llmService;
        this.chatAttachmentService = chatAttachmentService;
        this.shamsiDateUtil = shamsiDateUtil;
    }

    @Autowired(required = false)
    public void setSpreadsheetAnalysisService(SpreadsheetAnalysisService spreadsheetAnalysisService) {
        this.spreadsheetAnalysisService = spreadsheetAnalysisService;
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
        User user = userService.findByUsername(principal.getUsername());
        try {
            // Validate attachments and wait for extraction BEFORE reserving a model capacity slot (A34).
            chatAttachmentService.assertSendable(user, request.getChatbotId(), request.getSessionId(),
                    request.getAttachmentIds());
            String files = "";
            boolean oversized = false;
            try {
                files = attachmentContext(user, request.getSessionId(), request.getAttachmentIds(),
                        request.getMessage());
            } catch (AttachmentTooLargeException ex) {
                oversized = true;
            }
            try (var reservation = capacity.tryAcquire(user.getId(), request.getSessionId())) {
                if (reservation == null) {
                    return busyResponse();
                }
                ChatService.ChatResult result = chatService.sendMessage(user, request.getChatbotId(), request.getSessionId(),
                        request.getMessage(), request.getThinkingEnabled(), files, request.getAttachmentIds(),
                        request.getRetrievalMode(), oversized);
                chatAttachmentService.bindToSession(user, result.sessionId(), request.getAttachmentIds());

                log.info("Chat response: user={}, sessionId={}, answerLength={}",
                        principal.getUsername(), result.sessionId(), result.answer().length());
                ChatResponse response = ChatResponse.success(
                        result.sessionId(), result.sessionTitle(), result.answer(), result.citations());
                response.setBlocks(result.blocks());
                return ResponseEntity.ok(response);
            }
        } catch (QuotaExceededException e) {
            log.info("Token quota exceeded in chat send: user={}, message={}", principal.getUsername(), e.getMessage());
            return ResponseEntity.status(429).body(ChatResponse.error(e.getMessage()));
        } catch (SecurityException e) {
            log.warn("Access denied in chat send: user={}, error={}", principal.getUsername(), e.getMessage());
            return ResponseEntity.status(403).body(ChatResponse.error(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ChatResponse.error(e.getMessage()));
        } catch (Exception e) {
            log.error("Error processing chat message: user={}, chatbotId={}, error={}",
                    principal.getUsername(), request.getChatbotId(), e.getMessage(), e);
            return ResponseEntity.internalServerError().body(ChatResponse.error(FAILED));
        }
    }

    /**
     * Streams an LLM response token-by-token over Server-Sent Events ({@code text/event-stream}).
     *
     * <p>SSE event protocol:
     * <ol>
     *   <li>{@code event: meta} — {@code {"sessionId": 42, "sessionTitle": "..."}}</li>
     *   <li>{@code event: status} — {@code {"part": 2, "total": 5}} while a long document is read</li>
     *   <li>{@code event: citations} — {@code {"citations": [...]}}</li>
     *   <li>{@code event: token} — {@code {"delta": "..."}} (emitted per streamed chunk)</li>
     *   <li>{@code event: blocks} — validated ranges, with a final complete snapshot</li>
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
        boolean temporary = Boolean.TRUE.equals(request.getTemporary());
        // Wait for attachment readiness BEFORE acquiring a model capacity slot or committing the prompt (A13, A34).
        String files = "";
        boolean oversized = false;
        try {
            if (!regenerate && !temporary) {
                chatAttachmentService.assertSendable(user, request.getChatbotId(), request.getSessionId(),
                        request.getAttachmentIds());
            }
            if (!temporary) {
                try {
                    files = attachmentContext(user, request.getSessionId(),
                            regenerate ? List.of() : request.getAttachmentIds(), request.getMessage());
                } catch (AttachmentTooLargeException ex) {
                    oversized = true;
                }
            }
        } catch (QuotaExceededException e) {
            return ResponseEntity.status(429).contentType(MediaType.APPLICATION_JSON).body(ChatResponse.error(e.getMessage()));
        } catch (SecurityException e) {
            return ResponseEntity.status(403).contentType(MediaType.APPLICATION_JSON).body(ChatResponse.error(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().contentType(MediaType.APPLICATION_JSON).body(ChatResponse.error(e.getMessage()));
        }

        var reservation = capacity.tryAcquire(user.getId(), temporary ? null : request.getSessionId());
        if (reservation == null) {
            return busyResponse();
        }

        // Ownership transfers to the virtual thread only after successful submission.
        boolean submitted = false;
        com.hnp.privatechatbot.service.TokenQuotaService.Reservation quotaReservation = null;
        try {
            quotaReservation = chatService.reserveTurnQuota(user, request.getMessage(), files);
            ChatService.PreparedTurn turn;
            if (temporary) {
                turn = quotaReservation != null
                        ? chatService.prepareTemporaryTurn(user, request.getChatbotId(), request.getMessage(), request.getTemporaryHistory(), false)
                        : chatService.prepareTemporaryTurn(user, request.getChatbotId(), request.getMessage(), request.getTemporaryHistory());
            } else {
                turn = quotaReservation != null
                        ? chatService.prepareStreamingTurn(user, request.getChatbotId(), request.getSessionId(), request.getMessage(), regenerate, false)
                        : chatService.prepareStreamingTurn(user, request.getChatbotId(), request.getSessionId(), request.getMessage(), regenerate);
            }
            if (!regenerate && !temporary) {
                chatAttachmentService.bindToSession(user, turn.sessionId(), request.getAttachmentIds());
            }
            String streamFiles = files;
            boolean streamOversized = oversized;
            if (!temporary && request.getSessionId() == null && !reservation.bind(turn.sessionId())) {
                return busyResponse();
            }

            SseEmitter emitter = new SseEmitter(
                    Math.max(60_000L, (readTimeoutSeconds + wholeDocumentSeconds + 30L) * 1000L));
            Sinks.Empty<Void> stop = Sinks.empty();
            emitter.onCompletion(stop::tryEmitEmpty);
            emitter.onTimeout(stop::tryEmitEmpty);
            emitter.onError(error -> stop.tryEmitEmpty());
            Boolean thinking = canToggleThinkingForBot(user, turn.chatBot())
                    ? request.getThinkingEnabled() : null;
            var streamQuota = quotaReservation;
            streamExecutor.execute(() -> {
                try (reservation; streamQuota) {
                    writeStream(emitter, stop, user, turn, thinking, streamFiles,
                            (regenerate || temporary) ? List.of() : request.getAttachmentIds(),
                            request.getRetrievalMode(), streamOversized, temporary);
                } catch (Exception ex) {
                    log.error("Streaming turn failed for session {}", turn.sessionId(), ex);
                    sendSseEvent(emitter, "error", Map.of("errorMessage", "ذخیره یا دریافت پاسخ با خطا روبه‌رو شد."));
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
        } catch (QuotaExceededException e) {
            return ResponseEntity.status(429).contentType(MediaType.APPLICATION_JSON).body(ChatResponse.error(e.getMessage()));
        } catch (SecurityException e) {
            return ResponseEntity.status(403).contentType(MediaType.APPLICATION_JSON).body(ChatResponse.error(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().contentType(MediaType.APPLICATION_JSON).body(ChatResponse.error(e.getMessage()));
        } finally {
            if (!submitted) {
                if (quotaReservation != null) {
                    quotaReservation.close();
                }
                reservation.close();
            }
        }
    }

    /** Empty when this turn has no readable file. A mock attachment service returns null. */
    private String attachmentContext(User user, Long sessionId, java.util.List<String> attachmentIds, String question) {
        String text = chatAttachmentService.promptContext(user, sessionId, attachmentIds, question);
        return text == null ? "" : text;
    }

    /** Return a retryable response for both transports without exposing another user's activity. */
    private ResponseEntity<ChatResponse> busyResponse() {
        return ResponseEntity.status(429).contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.RETRY_AFTER, "2")
                .body(ChatResponse.error("سامانه یا این گفتگو در حال پردازش است. کمی بعد دوباره تلاش کنید."));
    }

    /**
     * A virtual thread owns the buffer, servlet writes and final database transaction.
     * Bounded demand keeps slow clients off the provider's callback threads. Closing
     * the stream cancels upstream even when a write fails before the next token.
     */
    private void writeStream(SseEmitter emitter, Sinks.Empty<Void> stop, User user,
                             ChatService.PreparedTurn turn, Boolean thinking, String attachmentContext,
                             List<String> attachmentIds, String retrievalMode, boolean oversized,
                             boolean temporary) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("sessionId", turn.sessionId());
        meta.put("sessionTitle", turn.sessionTitle() == null ? "" : turn.sessionTitle());
        meta.put("temporary", temporary);
        if (!sendSseEvent(emitter, "meta", meta)) {
            return;
        }

        // Phase 15 Layer 2: reuse pre-evaluated question guardrails (or evaluate if prepared by a test double).
        var qEval = turn.questionGuardrail() != null
                ? turn.questionGuardrail()
                : (guardrailService != null
                        ? guardrailService.evaluateQuestion(user, turn.chatBot(), turn.userMessage())
                        : com.hnp.privatechatbot.service.GuardrailService.Evaluation.pass(turn.userMessage()));
        if (qEval.blocked()) {
            String refusal = qEval.responseMessage();
            sendSseEvent(emitter, "token", Map.of("delta", refusal));
            ChatMessage saved = null;
            if (!temporary) {
                saved = chatService.finalizeStreamingTurn(turn, user, refusal, List.of(), 0, List.of());
            }
            Map<String, Object> done = new LinkedHashMap<>();
            done.put("sessionId", turn.sessionId());
            done.put("messageId", saved == null ? null : saved.getId());
            done.put("temporary", temporary);
            sendSseEvent(emitter, "done", done);
            return;
        }
        String effectiveQuestion = qEval.redacted() ? qEval.transformedText() : turn.userMessage();

        var left = new java.util.concurrent.atomic.AtomicBoolean();
        stop.asMono().subscribe(ignored -> { }, ignored -> { }, () -> left.set(true));
        ChatService.OpenedEvidence opened;
        try {
            opened = chatService.openEvidence(user, turn.chatBot(), turn.sessionId(), turn.history(),
                    effectiveQuestion, attachmentContext, attachmentIds, retrievalMode, oversized,
                    (part, total) -> !left.get() && sendSseEvent(emitter, "status", Map.of("part", part, "total", total)));
        } catch (WholeDocumentReader.Cancelled ex) {
            log.debug("Client left while a document was read: sessionId={}", turn.sessionId());
            if (!temporary) {
                chatService.recordUnansweredReading(turn, user, ex.readChars());
            }
            return;
        } catch (IllegalArgumentException ex) {
            sendSseEvent(emitter, "error", Map.of("errorMessage", ex.getMessage()));
            return;
        }
        String modelMessage = ChatService.applyCustomInstructions(user, turn.chatBot(),
                ChatService.modelMessage(effectiveQuestion, opened.text()), guardrailService);
        var rag = opened.rag();
        if (qEval.forceSourceOnly() && !turn.chatBot().isDocumentsOnly()) {
            boolean hasFiles = oversized || (attachmentContext != null && !attachmentContext.isBlank())
                    || (attachmentIds != null && !attachmentIds.isEmpty());
            boolean hasEv = rag != null && (rag.directAnswer() != null || rag.appendix() != null
                    || (rag.contextText() != null && !rag.contextText().isBlank()));
            if (!hasEv && !hasFiles) {
                rag = new LlmService.RagRetrievalResult("", List.of(),
                        "در اسناد این دستیار اطلاعاتی برای پاسخ به این سؤال پیدا نشد.");
            }
        }
        List<RagCitationDto> citations = new java.util.ArrayList<>(
                rag == null || rag.citations() == null ? List.of() : rag.citations());
        if (opened.privateCitations() != null && !opened.privateCitations().isEmpty()) {
            citations.addAll(0, opened.privateCitations());
        }
        var visible = visibleCitationsForBot(user, turn.chatBot(), citations);
        if (!visible.isEmpty() && !sendSseEvent(emitter, "citations", Map.of("citations", visible))) {
            return;
        }

        RichReply parser = new RichReply(turn.chatBot());
        StringBuilder answer = new StringBuilder();
        final int maxAnswerChars = 256_000;
        // When an ENFORCE answer guardrail is active (REDACT/REFUSE/REFER), buffer tokens before emitting so
        // unredacted or prohibited text NEVER crosses the SSE wire (Sec #2).
        boolean bufferForGuardrails = guardrailService != null && guardrailService.hasEnforcedAnswerRules(user, turn.chatBot());
        ChatStream.Failure failure = null;
        boolean connected = true;
        // Cancellation wraps all attempts and their delays. It cannot trigger an empty-response retry.
        List<Media> images = List.of();
        if (!temporary && chatAttachmentService != null) {
            List<Media> loaded = chatAttachmentService.visionMedia(user, turn.chatBot(), turn.sessionId(), attachmentIds);
            if (loaded != null) {
                images = loaded;
            }
        }
        List<Media> streamImages = images;
        final var finalRag = rag;
        try (var tokens = ChatStream.recover(turn.sessionId() != null ? turn.sessionId() : -1L,
                        () -> streamImages.isEmpty()
                                ? llmService.streamChat(turn.chatBot(), turn.history(), modelMessage, finalRag, thinking)
                                : llmService.streamChat(turn.chatBot(), turn.history(), modelMessage, finalRag, thinking, streamImages),
                        Duration.ofSeconds(readTimeoutSeconds))
                .takeUntilOther(stop.asMono())
                // Keep terminal errors behind buffered tokens to preserve partial answers.
                .materialize()
                .toStream(TOKEN_PREFETCH)) {
            var iterator = tokens.iterator();
            while (iterator.hasNext()) {
                var signal = iterator.next();
                if (signal.isOnError()) {
                    failure = ChatStream.classify(signal.getThrowable());
                    break;
                }
                if (signal.isOnComplete()) {
                    break;
                }
                var event = signal.get();
                if (event.nextAttempt() > 0) {
                    if (!sendSseEvent(emitter, "retry", Map.of("attempt", event.nextAttempt()))) {
                        connected = false;
                        break;
                    }
                    continue;
                }
                String delta = event.text();
                if (answer.length() + delta.length() > maxAnswerChars) {
                    int remain = maxAnswerChars - answer.length();
                    if (remain > 0) {
                        answer.append(delta, 0, remain);
                    }
                    break;
                }
                answer.append(delta);
                if (!bufferForGuardrails) {
                    // Keep raw tokens for legacy clients and attach ranges once fences close.
                    var closed = parser.feed(delta);
                    if (!sendSseEvent(emitter, "token", Map.of("delta", delta))
                            || (!closed.isEmpty() && !sendSseEvent(emitter, "blocks", Map.of("blocks", closed)))) {
                        connected = false;
                        break;
                    }
                }
            }
        } catch (RuntimeException ex) {
            failure = ChatStream.classify(ex);
            log.error("Stream processing failed for session {}: {}", turn.sessionId(), failure);
        }

        // Phase 15 Layer 2/3: evaluate answer guardrails before emitting buffered replies or persisting.
        String finalAnswer = answer.toString();
        var blocks = bufferForGuardrails ? List.<com.hnp.privatechatbot.dto.ReplyBlock>of() : parser.finish();
        if (!finalAnswer.isEmpty() && guardrailService != null) {
            var aEval = guardrailService.evaluateAnswer(user, turn.chatBot(), finalAnswer);
            if (aEval.blocked() || aEval.redacted()) {
                finalAnswer = aEval.transformedText();
            }
            if (bufferForGuardrails) {
                RichReply guardedParser = new RichReply(turn.chatBot());
                guardedParser.feed(finalAnswer);
                blocks = guardedParser.finish();
                if (connected) {
                    if (!sendSseEvent(emitter, "token", Map.of("delta", finalAnswer))
                            || (!blocks.isEmpty() && !sendSseEvent(emitter, "blocks", Map.of("blocks", blocks)))) {
                        connected = false;
                    }
                }
            } else if (aEval.blocked() || aEval.redacted()) {
                RichReply guardedParser = new RichReply(turn.chatBot());
                guardedParser.feed(finalAnswer);
                blocks = guardedParser.finish();
                if (connected) {
                    sendSseEvent(emitter, "replace", Map.of("content", finalAnswer));
                }
            }
        } else if (bufferForGuardrails && !finalAnswer.isEmpty() && connected) {
            RichReply bufferedParser = new RichReply(turn.chatBot());
            bufferedParser.feed(finalAnswer);
            blocks = bufferedParser.finish();
            if (!sendSseEvent(emitter, "token", Map.of("delta", finalAnswer))
                    || (!blocks.isEmpty() && !sendSseEvent(emitter, "blocks", Map.of("blocks", blocks)))) {
                connected = false;
            }
        }

        // Persist exactly the validated snapshot shown by the browser, outside the parsing loop.
        // Never overwrite a complete earlier reply during regeneration when generation failed or aborted (A12).
        ChatMessage saved = null;
        int promptTokens = ChatService.estimatePromptTokens(turn.history(), modelMessage, finalRag);
        if (temporary) {
            if (!finalAnswer.isEmpty()) {
                chatService.recordTemporaryTurnUsage(user, turn.chatBot(), promptTokens, ChatService.estimateTokens(finalAnswer));
            }
        } else {
            boolean failedRegeneration = turn.replacedMessageId() != null && (failure != null || !connected);
            if (failedRegeneration) {
                chatService.recordFailedRegenerationUsage(turn, user, promptTokens, ChatService.estimateTokens(finalAnswer));
            } else if (!finalAnswer.isEmpty()) {
                saved = chatService.finalizeStreamingTurn(turn, user, finalAnswer, citations, promptTokens, blocks);
            } else if (finalRag != null) {
                chatService.recordUnansweredReading(turn, user, finalRag.readChars());
            }
        }
        if (!connected) {
            return;
        }
        if (!blocks.isEmpty()) sendSseEvent(emitter, "blocks", Map.of("blocks", blocks, "complete", true));
        if (failure != null || finalAnswer.isEmpty()) {
            if (failure == null) failure = ChatStream.Failure.EMPTY;
            sendSseEvent(emitter, "error", Map.of("code", failure.name(),
                    "errorMessage", streamError(failure, !finalAnswer.isEmpty())));
            return;
        }
        Map<String, Object> done = new LinkedHashMap<>();
        done.put("sessionId", turn.sessionId());
        done.put("messageId", saved == null ? null : saved.getId());
        done.put("temporary", temporary);
        sendSseEvent(emitter, "done", done);
    }

    /** Return safe UI copy without exposing provider responses or internal configuration. */
    private static String streamError(ChatStream.Failure failure, boolean partial) {
        String message = switch (failure) {
            case EMPTY -> "مدل پس از سه تلاش پاسخی نداد. کمی بعد دوباره امتحان کنید.";
            case TRUNCATED -> "ظرفیت پاسخ مدل تمام شد. درخواست را کوتاه‌تر یا به چند بخش تقسیم کنید.";
            case FILTERED -> "سرویس مدل پاسخ را به دلیل محدودیت محتوا متوقف کرد.";
            case TOOL_CALL -> "مدل درخواست اجرای ابزاری را فرستاد که در این گفتگو در دسترس نیست.";
            case TIMEOUT -> "زمان انتظار برای پاسخ مدل به پایان رسید.";
            case TRANSIENT -> "ارتباط با سرویس مدل قطع شد.";
            case PROVIDER -> "سرویس مدل نتوانست درخواست را کامل کند.";
        };
        return partial ? message + " بخش دریافت‌شده ذخیره شد." : message;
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
            return ResponseEntity.internalServerError().body(ChatResponse.error(FAILED));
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

    /**
     * Downloads the verified workbook for one stored calculation. The owner check and the total
     * reconciliation happen before any byte is returned.
     */
    @GetMapping("/analysis/{snapshotId}/export")
    public ResponseEntity<byte[]> exportAnalysis(@PathVariable String snapshotId,
                                                 @AuthenticationPrincipal UserDetails principal) {
        if (spreadsheetAnalysisService == null) {
            return ResponseEntity.badRequest().build();
        }
        User user = userService.findByUsername(principal.getUsername());
        try {
            var file = spreadsheetAnalysisService.export(user, snapshotId);
            ContentDisposition disposition = ContentDisposition.attachment()
                    .filename(file.filename(), StandardCharsets.UTF_8)
                    .build();
            return ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
                    .header(HttpHeaders.CACHE_CONTROL, "no-store")
                    .header("X-Content-Type-Options", "nosniff")
                    .contentType(MediaType.parseMediaType(file.mediaType()))
                    .body(file.bytes());
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest()
                    .contentType(new MediaType("text", "plain", StandardCharsets.UTF_8))
                    .body(e.getMessage().getBytes(StandardCharsets.UTF_8));
        }
    }

    /**
     * Downloads a workbook or PDF that was rendered from one stored calculation.
     * The source spreadsheet is not opened again.
     */
    @GetMapping("/analysis/reports/{reportId}/export")
    public ResponseEntity<byte[]> exportAnalysisReport(@PathVariable String reportId,
                                                       @RequestParam String format,
                                                       @AuthenticationPrincipal UserDetails principal) {
        if (spreadsheetAnalysisService == null) {
            return ResponseEntity.badRequest().build();
        }
        User user = userService.findByUsername(principal.getUsername());
        try {
            var file = spreadsheetAnalysisService.exportReport(user, reportId, format);
            ContentDisposition disposition = ContentDisposition.attachment()
                    .filename(file.filename(), StandardCharsets.UTF_8)
                    .build();
            return ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
                    .header(HttpHeaders.CACHE_CONTROL, "no-store")
                    .header("X-Content-Type-Options", "nosniff")
                    .contentType(MediaType.parseMediaType(file.mediaType()))
                    .body(file.bytes());
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest()
                    .contentType(new MediaType("text", "plain", StandardCharsets.UTF_8))
                    .body(e.getMessage().getBytes(StandardCharsets.UTF_8));
        }
    }

    /**
     * Retries a failed workbook or PDF format via CSRF-protected POST only so GET previews never mutate state (A37).
     */
    @PostMapping("/analysis/reports/{reportId}/retry")
    public ResponseEntity<byte[]> retryAnalysisReport(@PathVariable String reportId,
                                                      @RequestParam String format,
                                                      @AuthenticationPrincipal UserDetails principal) {
        if (spreadsheetAnalysisService == null) {
            return ResponseEntity.badRequest().build();
        }
        User user = userService.findByUsername(principal.getUsername());
        try {
            String status = spreadsheetAnalysisService.retryReport(user, reportId, format);
            return ResponseEntity.ok()
                    .header(HttpHeaders.CACHE_CONTROL, "no-store")
                    .contentType(new MediaType("text", "plain", StandardCharsets.UTF_8))
                    .body(status.getBytes(StandardCharsets.UTF_8));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest()
                    .contentType(new MediaType("text", "plain", StandardCharsets.UTF_8))
                    .body(e.getMessage().getBytes(StandardCharsets.UTF_8));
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

    /** Assigns or clears a personal folder label on an owned conversation session (Phase 12). */
    @PatchMapping("/session/{sessionId}/folder")
    public ResponseEntity<Map<String, Object>> updateSessionFolder(@PathVariable Long sessionId,
                                                                   @RequestBody(required = false) Map<String, String> body,
                                                                   @AuthenticationPrincipal UserDetails principal) {
        try {
            User user = userService.findByUsername(principal.getUsername());
            String folder = body != null ? body.get("folderName") : null;
            ChatSession updated = chatService.updateSessionFolder(sessionId, user, folder);
            return ResponseEntity.ok(Map.of(
                    "success", true,
                    "sessionId", updated.getId(),
                    "folderName", updated.getFolderName() != null ? updated.getFolderName() : ""
            ));
        } catch (SecurityException ex) {
            return ResponseEntity.status(403).body(Map.of("success", false, "error", ex.getMessage()));
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "error", ex.getMessage()));
        }
    }

    /** Updates the authenticated user's personal custom response instructions (Phase 12). */
    @PatchMapping("/preferences/instructions")
    public ResponseEntity<Map<String, Object>> updateCustomInstructions(@RequestBody(required = false) Map<String, String> body,
                                                                        @AuthenticationPrincipal UserDetails principal) {
        try {
            User user = userService.findByUsername(principal.getUsername());
            String saved = chatService.updateCustomInstructions(user, body != null ? body.get("instructions") : null);
            return ResponseEntity.ok(Map.of("success", true, "instructions", saved));
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "error", ex.getMessage()));
        }
    }

    /** Lists enabled slash-command prompt templates visible for the requested chatbot (Phase 12). */
    @GetMapping("/prompts")
    public ResponseEntity<List<com.hnp.privatechatbot.service.PromptTemplateService.PromptItem>> listPrompts(
            @RequestParam(required = false) Long chatbotId,
            @AuthenticationPrincipal UserDetails principal) {
        if (promptTemplateService == null) {
            return ResponseEntity.ok(List.of());
        }
        User user = userService.findByUsername(principal.getUsername());
        com.hnp.privatechatbot.entity.ChatBot bot = null;
        if (chatbotId != null) {
            bot = chatService.getAccessibleChatBots(user).stream()
                    .filter(b -> b.getId().equals(chatbotId))
                    .findFirst()
                    .orElse(null);
            if (bot == null) {
                return ResponseEntity.status(403).body(List.of());
            }
        }
        return ResponseEntity.ok(promptTemplateService.listAvailableForChat(user, bot));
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

    /**
     * Downloads one saved assistant reply. {@code format} is {@code pdf} or {@code xlsx}.
     * {@code block} selects one validated table when a reply contains more than one.
     */
    @GetMapping("/message/{messageId}/export")
    public ResponseEntity<byte[]> exportReply(@PathVariable Long messageId,
                                              @RequestParam String format,
                                              @RequestParam(required = false) Integer block,
                                              @AuthenticationPrincipal UserDetails principal) {
        return buildExportResponse(userService.findByUsername(principal.getUsername()),
                messageId, format, block, Map.of());
    }

    /**
     * Downloads one saved assistant reply as PDF, accepting optional browser-rendered chart/diagram
     * PNG images (base64 data URLs keyed by block index). Images are only embedded when the caller
     * holds {@link Permission#CHAT_DOWNLOAD_VISUAL}; otherwise charts fall back to bordered data tables.
     */
    @PostMapping("/message/{messageId}/export")
    public ResponseEntity<byte[]> exportReplyWithVisuals(@PathVariable Long messageId,
                                                         @RequestParam(defaultValue = "pdf") String format,
                                                         @RequestParam(required = false) Integer block,
                                                         @RequestBody(required = false) Map<String, Object> body,
                                                         @AuthenticationPrincipal UserDetails principal) {
        User user = userService.findByUsername(principal.getUsername());
        Map<Integer, byte[]> decodedImages = decodeExportImages(body);
        return buildExportResponse(user, messageId, format, block, decodedImages);
    }

    private ResponseEntity<byte[]> buildExportResponse(User user, Long messageId, String format, Integer block,
                                                       Map<Integer, byte[]> visualImages) {
        try {
            var file = (visualImages == null || visualImages.isEmpty())
                    ? chatService.exportReply(user, messageId, format, block)
                    : chatService.exportReply(user, messageId, format, block, visualImages);
            ContentDisposition disposition = ContentDisposition.attachment()
                    .filename(file.filename(), StandardCharsets.UTF_8)
                    .build();
            return ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
                    .header(HttpHeaders.CACHE_CONTROL, "no-store")
                    .header("X-Content-Type-Options", "nosniff")
                    .contentType(MediaType.parseMediaType(file.mediaType()))
                    .body(file.bytes());
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest()
                    .contentType(new MediaType("text", "plain", StandardCharsets.UTF_8))
                    .body(e.getMessage().getBytes(StandardCharsets.UTF_8));
        }
    }

    /** Decodes up to 8 base64 PNG payloads supplied by the chat page for PDF embedding. */
    private static Map<Integer, byte[]> decodeExportImages(Map<String, Object> body) {
        if (body == null || !(body.get("images") instanceof Map<?, ?> rawImages) || rawImages.isEmpty()) {
            return Map.of();
        }
        Map<Integer, byte[]> decoded = new LinkedHashMap<>();
        int count = 0;
        for (Map.Entry<?, ?> entry : rawImages.entrySet()) {
            if (count >= 8) break;
            if (entry.getKey() == null || !(entry.getValue() instanceof String rawVal) || rawVal.isBlank()) {
                continue;
            }
            int idx;
            try {
                idx = Integer.parseInt(entry.getKey().toString().trim());
            } catch (NumberFormatException ex) {
                continue;
            }
            if (idx < 0 || idx >= 16) continue;
            String base64 = rawVal.startsWith("data:") ? rawVal.substring(rawVal.indexOf(',') + 1) : rawVal;
            if (base64.length() > 6_000_000) continue; // ~4.5 MB decoded ceiling
            try {
                decoded.put(idx, java.util.Base64.getDecoder().decode(base64));
                count++;
            } catch (IllegalArgumentException ignored) {
                // Malformed base64 is safely skipped; server falls back to data table.
            }
        }
        return decoded;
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

    /** A refused tool answers 403 in every route of this controller. */
    @ExceptionHandler(SecurityException.class)
    ResponseEntity<Map<String, Object>> denied(SecurityException e) {
        return ResponseEntity.status(403).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("success", false, "errorMessage", String.valueOf(e.getMessage())));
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

    private boolean canToggleThinkingForBot(User user, com.hnp.privatechatbot.entity.ChatBot bot) {
        if (user == null) return false;
        if (user.hasRole("ROLE_ADMIN")) return true;
        if (chatbotAccessService != null && bot != null) {
            return chatbotAccessService.hasPermissionForChatBot(user, bot, Permission.CHAT_THINKING_TOGGLE);
        }
        return user.hasPermission(Permission.CHAT_THINKING_TOGGLE);
    }

    private List<RagCitationDto> visibleCitationsForBot(User user, com.hnp.privatechatbot.entity.ChatBot bot,
                                                        List<RagCitationDto> citations) {
        if (user == null || citations == null || citations.isEmpty()) return List.of();
        if (user.hasRole("ROLE_ADMIN")) return citations;
        boolean allowed = (chatbotAccessService != null && bot != null)
                ? chatbotAccessService.hasPermissionForChatBot(user, bot, Permission.CHAT_VIEW_CITATIONS)
                : user.hasPermission(Permission.CHAT_VIEW_CITATIONS);
        if (!allowed) return List.of();
        return citations.stream().map(c -> new RagCitationDto(c.source(), c.location(), c.snippet(), c.documentId()))
                .toList();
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
