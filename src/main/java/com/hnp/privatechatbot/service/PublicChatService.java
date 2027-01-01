package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.dto.RagCitationDto;
import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.entity.ChatMessage;
import com.hnp.privatechatbot.entity.PublicChatUsage;
import com.hnp.privatechatbot.repository.ChatBotRepository;
import com.hnp.privatechatbot.repository.PublicChatUsageRepository;
import com.hnp.privatechatbot.util.SlidingWindow;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Isolated orchestration and security guard for unauthenticated public chatbots ({@code /public/chat/{slug}}).
 *
 * <p>Enforces every operational safeguard before invoking the LLM:
 * <ol>
 *   <li>Global master switch ({@code public.chat.enabled}) and active {@code publicAccess} flag on the chatbot</li>
 *   <li>Strict input message length limit</li>
 *   <li>Per-IP rolling 60-minute request rate limit</li>
 *   <li>Per-session anonymous token budget (preserved even when the visitor clears chat history)</li>
 *   <li>Per-chatbot daily token cap and global daily token cap across ALL public chatbots combined</li>
 *   <li>Dedicated public concurrency ceiling so anonymous traffic can never starve internal staff</li>
 *   <li>Strict {@code SCOPED}-only RAG isolation (no {@code GLOBAL} docs, no database reports, no attachments, no thinking)</li>
 * </ol>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class PublicChatService {

    /** Allowed slug syntax for public URLs ({@code /public/chat/{slug}}). */
    public static final Pattern SLUG_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9-]{1,78}[a-z0-9]$");
    /** Most anonymous sessions kept in memory. The least recently used one is dropped first. */
    private static final int MAX_SESSIONS = 20_000;
    private static final long SESSION_TTL_MS = Duration.ofHours(2).toMillis();

    private final ChatBotRepository chatBotRepository;
    private final PublicChatUsageRepository usageRepository;
    private final AppSettingService appSettingService;
    private final LlmService llmService;
    private final ChatCapacity chatCapacity;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ChatbotAccessService chatbotAccessService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private GuardrailService guardrailService;

    /** Dedicated in-flight counter isolating public concurrency from internal staff capacity. */
    private final AtomicInteger publicInFlight = new AtomicInteger(0);

    /** Rolling hourly request timestamps keyed by client IP address. */
    private final SlidingWindow ipWindows = new SlidingWindow(Duration.ofHours(1), 50_000);

    /** Ephemeral anonymous session state (messages + non-resettable session token counter). */
    private final Map<String, AnonymousSession> anonymousSessions = Collections.synchronizedMap(
            new LinkedHashMap<>(16, .75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, AnonymousSession> eldest) {
                    return size() > MAX_SESSIONS && !eldest.getValue().answering.get();
                }
            });

    /** Validated context handed to synchronous or streaming execution once all gates pass. */
    public record PreparedPublicTurn(
            ChatBot chatBot,
            String sessionKey,
            String clientIp,
            String userMessage,
            List<ChatMessage> history,
            LlmService.RagRetrievalResult rag,
            List<RagCitationDto> publicCitations,
            long estimatedPromptTokens,
            long sessionTokenLimit,
            int maxOutputTokens,
            PublicSlot slot,
            long historyGeneration,
            GuardrailService.Evaluation questionGuardrail
    ) {
        public PreparedPublicTurn(ChatBot chatBot, String sessionKey, String clientIp, String userMessage,
                                  List<ChatMessage> history, LlmService.RagRetrievalResult rag,
                                  List<RagCitationDto> publicCitations, long estimatedPromptTokens,
                                  long sessionTokenLimit, int maxOutputTokens, PublicSlot slot,
                                  long historyGeneration) {
            this(chatBot, sessionKey, clientIp, userMessage, history, rag, publicCitations,
                    estimatedPromptTokens, sessionTokenLimit, maxOutputTokens, slot, historyGeneration, null);
        }

        public PreparedPublicTurn(ChatBot chatBot, String sessionKey, String clientIp, String userMessage,
                                  List<ChatMessage> history, LlmService.RagRetrievalResult rag,
                                  List<RagCitationDto> publicCitations, long estimatedPromptTokens,
                                  long sessionTokenLimit, int maxOutputTokens, PublicSlot slot) {
            this(chatBot, sessionKey, clientIp, userMessage, history, rag, publicCitations,
                    estimatedPromptTokens, sessionTokenLimit, maxOutputTokens, slot, 0L, null);
        }
    }

    /** Snapshot of remaining anonymous session budget returned to the public UI. */
    public record SessionUsageView(long tokensUsed, long sessionLimit, long remaining) {}

    /** Aggregate daily usage across all public chatbots for the admin settings dashboard. */
    public record TodaySummary(long totalRequests, long totalTokens) {}

    /** Result of a synchronous public chat exchange. */
    public record SyncReply(String answer, List<RagCitationDto> citations, SessionUsageView usage) {}

    /** Exception carrying an HTTP status code (400, 404, 429, 503) and safe Persian message. */
    public static final class PublicChatException extends RuntimeException {
        private final int status;

        public PublicChatException(int status, String message) {
            super(message);
            this.status = status;
        }

        public int status() {
            return status;
        }
    }

    /** Holds both the dedicated public concurrency slot and a shared {@link ChatCapacity} reservation. */
    public final class PublicSlot implements AutoCloseable {
        private final ChatCapacity.Reservation sharedReservation;
        private boolean closed;
        private AnonymousSession session;

        private PublicSlot(ChatCapacity.Reservation sharedReservation) {
            this.sharedReservation = sharedReservation;
        }

        @Override
        public void close() {
            synchronized (this) {
                if (!closed) {
                    closed = true;
                    publicInFlight.decrementAndGet();
                    if (session != null) {
                        session.answering.set(false);
                    }
                    if (sharedReservation != null) {
                        sharedReservation.close();
                    }
                }
            }
        }
    }

    /** Validates and normalizes a public slug configured by {@code ROLE_ADMIN}. */
    public static String normalizeSlug(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        if (!SLUG_PATTERN.matcher(normalized).matches()) {
            throw new IllegalArgumentException(
                    "شناسه آدرس عمومی (Slug) باید ۳ تا ۸۰ کاراکتر و شامل حروف کوچک انگلیسی، عدد و خط تیره (-) باشد");
        }
        return normalized;
    }

    /** Resolves an active, published public chatbot by slug (requires master switch enabled). */
    @Transactional(readOnly = true)
    public ChatBot resolveActivePublicBot(String slug) {
        AppSettingService.PublicChatSettings settings = appSettingService.getPublicChatSettings();
        if (!settings.enabled()) {
            throw new PublicChatException(404, "دسترسی عمومی چت‌بات‌ها در حال حاضر غیرفعال است.");
        }
        if (slug == null || slug.isBlank()) {
            throw new PublicChatException(404, "چت‌بات عمومی مورد نظر یافت نشد.");
        }
        return chatBotRepository.findByPublicSlugIgnoreCaseAndPublicAccessTrueAndActiveTrue(slug.trim())
                .orElseThrow(() -> new PublicChatException(404, "چت‌بات عمومی مورد نظر یافت نشد یا غیرفعال است."));
    }

    /** Returns current session token consumption for display on the public page. */
    @Transactional(readOnly = true)
    public SessionUsageView currentSessionUsage(ChatBot bot, String httpSessionId) {
        AppSettingService.PublicChatSettings settings = appSettingService.getPublicChatSettings();
        long limit = effectiveSessionTokenLimit(bot, settings);
        String key = sessionKey(httpSessionId, bot.getId());
        AnonymousSession session = anonymousSessions.get(key);
        long used = session != null ? session.tokensUsed : 0L;
        long remaining = limit > 0 ? Math.max(0L, limit - used) : -1L;
        return new SessionUsageView(used, limit, remaining);
    }

    /** Clears ephemeral conversation messages for this anonymous session while preserving its token tally (A19). */
    public void resetSessionHistory(ChatBot bot, String httpSessionId) {
        String key = sessionKey(httpSessionId, bot.getId());
        AnonymousSession session = anonymousSessions.get(key);
        if (session != null) {
            synchronized (session) {
                session.generation++;
                session.history.clear();
                session.lastTouchedMs = System.currentTimeMillis();
            }
        }
    }

    /** Returns today's aggregate public request and token counters for {@code /admin/settings}. */
    @Transactional(readOnly = true)
    public TodaySummary todaySummary() {
        LocalDate today = LocalDate.now();
        return new TodaySummary(
                usageRepository.sumRequestsByDate(today),
                usageRepository.sumTotalTokensByDate(today)
        );
    }

    /**
     * Enforces all public safety gates, acquires a dedicated concurrency slot, and runs strict
     * {@code SCOPED}-only RAG retrieval. Caller MUST close {@link PreparedPublicTurn#slot()}.
     */
    public PreparedPublicTurn prepareTurn(String slug, String httpSessionId, String clientIp, String rawMessage) {
        return prepareTurn(slug, () -> httpSessionId, clientIp, rawMessage);
    }

    /**
     * @param httpSessionId called only after the request passed the limit of its address, because it may create a
     *                      server session and a refused request must not use memory
     */
    public PreparedPublicTurn prepareTurn(String slug, Supplier<String> httpSessionId, String clientIp, String rawMessage) {
        AppSettingService.PublicChatSettings settings = appSettingService.getPublicChatSettings();
        ChatBot bot = resolveActivePublicBot(slug);

        String message = rawMessage == null ? "" : rawMessage.trim();
        if (message.isEmpty()) {
            throw new PublicChatException(400, "متن پیام نمی‌تواند خالی باشد.");
        }
        int maxChars = effectiveMaxMessageChars(bot, settings);
        if (message.length() > maxChars) {
            throw new PublicChatException(400, "طول پیام بیش از حد مجاز (" + maxChars + " کاراکتر) است.");
        }

        // 1. The limit of the address comes first, so a refused request costs no query and no memory
        if (!tryConsumeIpQuota(clientIp, settings.ipRequestsPerHour())) {
            log.warn("Public chat IP rate limit exceeded: chatbotId={}, ip={}, limit={}/hr",
                    bot.getId(), sanitizeIp(clientIp), settings.ipRequestsPerHour());
            throw new PublicChatException(429, "تعداد درخواست‌های شما در یک ساعت گذشته بیش از حد مجاز بوده است. لطفاً کمی بعد دوباره تلاش کنید.");
        }

        // 2. Check daily caps (per-bot and combined global public cap) before acquiring slots
        LocalDate today = LocalDate.now();
        long botDailyLimit = effectiveBotDailyTokenLimit(bot, settings);
        if (botDailyLimit > 0) {
            long botUsedToday = usageRepository.findByUsageDateAndChatbotId(today, bot.getId())
                    .map(PublicChatUsage::getTotalTokens)
                    .orElse(0L);
            if (botUsedToday >= botDailyLimit) {
                log.info("Public bot daily token cap reached: chatbotId={}, used={}/{}",
                        bot.getId(), botUsedToday, botDailyLimit);
                throw new PublicChatException(429, "سقف مصرف روزانه این چت‌بات عمومی تکمیل شده است. لطفاً فردا دوباره تلاش کنید.");
            }
        }
        if (settings.globalDailyTokenLimit() > 0) {
            long globalUsedToday = usageRepository.sumTotalTokensByDate(today);
            if (globalUsedToday >= settings.globalDailyTokenLimit()) {
                log.info("Global public daily token cap reached: used={}/{}",
                        globalUsedToday, settings.globalDailyTokenLimit());
                throw new PublicChatException(429, "سقف مصرف روزانه چت‌بات‌های عمومی سازمان تکمیل شده است. لطفاً فردا دوباره تلاش کنید.");
            }
        }

        // 3. Check anonymous session token cap & acquire concurrency + per-session turn lock BEFORE snapshotting history (A19)
        long sessionLimit = effectiveSessionTokenLimit(bot, settings);
        String key = sessionKey(httpSessionId.get(), bot.getId());
        AnonymousSession session = anonymousSessions.computeIfAbsent(key, k -> new AnonymousSession());

        PublicSlot slot = tryAcquirePublicSlot(settings.maxConcurrentRequests());
        if (slot == null) {
            log.info("Public chat concurrency ceiling reached: chatbotId={}, inFlight={}/{}",
                    bot.getId(), publicInFlight.get(), settings.maxConcurrentRequests());
            throw new PublicChatException(429, "ظرفیت پاسخ‌گویی چت‌بات عمومی در حال حاضر پر است. لحظاتی بعد دوباره تلاش کنید.");
        }

        // One answer at a time, so parallel questions cannot pass the token limit of the session together.
        if (!session.answering.compareAndSet(false, true)) {
            slot.close();
            throw new PublicChatException(429, "پاسخ قبلی هنوز در حال آماده شدن است. پس از پایان آن دوباره تلاش کنید.");
        }
        slot.session = session;

        List<ChatMessage> historySnapshot;
        long sessionTokensUsed;
        long historyGeneration;
        synchronized (session) {
            session.lastTouchedMs = System.currentTimeMillis();
            sessionTokensUsed = session.tokensUsed;
            historyGeneration = session.generation;
            historySnapshot = copyHistory(session.history, settings.maxHistoryTurns());
        }
        if (sessionLimit > 0 && sessionTokensUsed >= sessionLimit) {
            slot.close();
            log.info("Public session token limit reached: chatbotId={}, ip={}, used={}/{}",
                    bot.getId(), sanitizeIp(clientIp), sessionTokensUsed, sessionLimit);
            throw new PublicChatException(429, "سقف مصرف توکن این نشست به پایان رسیده است.");
        }

        try {
            // Phase 15 Policy Guardrails also apply to unauthenticated public chatbots (Sec #1).
            GuardrailService.Evaluation qEval = guardrailService != null
                    ? guardrailService.evaluateQuestion(null, bot, message)
                    : null;
            String effectiveMessage = (qEval != null && qEval.redacted()) ? qEval.transformedText() : message;
            if (qEval != null && qEval.blocked()) {
                return new PreparedPublicTurn(
                        bot, key, sanitizeIp(clientIp), effectiveMessage, historySnapshot,
                        LlmService.RagRetrievalResult.empty(), List.of(),
                        1L, sessionLimit, settings.maxOutputTokens(), slot, historyGeneration, qEval
                );
            }
            LlmService.RagRetrievalResult rag = DocumentsOnlyPolicy.smallTalk(bot, effectiveMessage);
            if (rag == null) {
                java.util.Set<Long> open = chatbotAccessService == null ? null : chatbotAccessService.publicDocuments(bot);
                rag = DocumentsOnlyPolicy.enforce(bot, open == null ? llmService.retrieveRag(bot, historySnapshot, effectiveMessage)
                        : llmService.retrieveRag(bot, historySnapshot, effectiveMessage, open), false);
            }
            if (qEval != null && qEval.forceSourceOnly() && !bot.isDocumentsOnly()) {
                boolean hasEv = rag != null && (rag.directAnswer() != null || rag.appendix() != null
                        || (rag.contextText() != null && !rag.contextText().isBlank()));
                if (!hasEv) {
                    rag = new LlmService.RagRetrievalResult("", List.of(),
                            "در اسناد این دستیار اطلاعاتی برای پاسخ به این سؤال پیدا نشد.");
                }
            }
            List<RagCitationDto> publicCitations = sanitizePublicCitations(bot, rag);
            if (!bot.isPublicShowSources() && rag != null) {
                rag = rag.withoutSources();
            }
            long promptTokens = estimateTokens(historySnapshot, effectiveMessage, rag);
            if (sessionLimit > 0 && (sessionTokensUsed + promptTokens) > sessionLimit) {
                slot.close();
                throw new PublicChatException(429, "سقف مصرف توکن این نشست برای پردازش این پیام کافی نیست.");
            }
            return new PreparedPublicTurn(
                    bot, key, sanitizeIp(clientIp), effectiveMessage, historySnapshot, rag, publicCitations,
                    promptTokens, sessionLimit, settings.maxOutputTokens(), slot, historyGeneration, qEval
            );
        } catch (RuntimeException ex) {
            slot.close();
            throw ex;
        }
    }

    /** Executes a synchronous public turn and records token usage. */
    public SyncReply sendSync(String slug, String httpSessionId, String clientIp, String rawMessage) {
        return sendSync(slug, () -> httpSessionId, clientIp, rawMessage);
    }

    /** As above, with the session created only for an accepted request. */
    public SyncReply sendSync(String slug, Supplier<String> httpSessionId, String clientIp, String rawMessage) {
        PreparedPublicTurn turn = prepareTurn(slug, httpSessionId, clientIp, rawMessage);
        try (PublicSlot ignored = turn.slot()) {
            if (turn.questionGuardrail() != null && turn.questionGuardrail().blocked()) {
                String refusal = turn.questionGuardrail().responseMessage();
                SessionUsageView usage = recordCompletedTurn(turn, refusal);
                return new SyncReply(refusal, List.of(), usage);
            }
            String answer = llmService.publicChat(
                    turn.chatBot(), turn.history(), turn.userMessage(), turn.rag(), turn.maxOutputTokens());
            if (guardrailService != null && answer != null && !answer.isBlank()) {
                GuardrailService.Evaluation aEval = guardrailService.evaluateAnswer(null, turn.chatBot(), answer);
                if (aEval.blocked() || aEval.redacted()) {
                    answer = aEval.transformedText();
                }
            }
            SessionUsageView usage = recordCompletedTurn(turn, answer);
            return new SyncReply(answer, turn.publicCitations(), usage);
        }
    }

    /** Records ephemeral history and durable daily usage once a public turn completes. */
    public SessionUsageView recordCompletedTurn(PreparedPublicTurn turn, String assistantAnswer) {
        long outputTokens = estimateTextTokens(assistantAnswer);
        long totalTurnTokens = Math.max(1L, turn.estimatedPromptTokens() + outputTokens);

        AnonymousSession session = anonymousSessions.computeIfAbsent(turn.sessionKey(), k -> new AnonymousSession());
        long newSessionTotal;
        synchronized (session) {
            session.tokensUsed += totalTurnTokens;
            session.lastTouchedMs = System.currentTimeMillis();
            // Do not resurrect cleared history if the visitor clicked Reset while this turn was streaming (A19).
            if (session.generation == turn.historyGeneration()
                    && assistantAnswer != null && !assistantAnswer.isBlank()) {
                session.history.addLast(ephemeralMessage(ChatMessage.Role.USER, turn.userMessage()));
                session.history.addLast(ephemeralMessage(ChatMessage.Role.ASSISTANT, assistantAnswer));
                int maxEntries = Math.max(0, appSettingService.getPublicChatSettings().maxHistoryTurns()) * 2;
                while (session.history.size() > maxEntries) {
                    session.history.pollFirst();
                }
            }
            newSessionTotal = session.tokensUsed;
        }

        incrementDailyUsage(turn.chatBot().getId(), totalTurnTokens);
        log.info("Public chat completed: chatbotId={}, slug={}, ip={}, tokens={}",
                turn.chatBot().getId(), turn.chatBot().getPublicSlug(), turn.clientIp(), totalTurnTokens);

        long remaining = turn.sessionTokenLimit() > 0
                ? Math.max(0L, turn.sessionTokenLimit() - newSessionTotal)
                : -1L;
        return new SessionUsageView(newSessionTotal, turn.sessionTokenLimit(), remaining);
    }

    /**
     * Adds one answer to the daily counters. The database does the addition, so parallel answers and several
     * application instances never overwrite each other. Each statement commits on its own, because a refused
     * insert would make a surrounding PostgreSQL transaction unusable.
     */
    private void incrementDailyUsage(Long chatbotId, long tokens) {
        LocalDate today = LocalDate.now();
        if (usageRepository.add(today, chatbotId, tokens) > 0) {
            return;
        }
        try {
            usageRepository.insertFirst(today, chatbotId, tokens);
        } catch (DataIntegrityViolationException ex) {
            // Another answer created the row of this day in the meantime.
            if (usageRepository.add(today, chatbotId, tokens) == 0) {
                throw ex;
            }
        }
    }

    private PublicSlot tryAcquirePublicSlot(int maxPublicConcurrent) {
        while (true) {
            int current = publicInFlight.get();
            if (current >= maxPublicConcurrent) {
                return null;
            }
            if (publicInFlight.compareAndSet(current, current + 1)) {
                ChatCapacity.Reservation shared = chatCapacity.tryAcquire(-1L, null);
                if (shared == null) {
                    publicInFlight.decrementAndGet();
                    return null;
                }
                return new PublicSlot(shared);
            }
        }
    }

    private boolean tryConsumeIpQuota(String clientIp, int maxPerHour) {
        return ipWindows.allow(sanitizeIp(clientIp), maxPerHour);
    }

    /** Removes addresses without a recent request and expired sessions, also when nobody uses a public chatbot. */
    @Scheduled(fixedDelay = 10, initialDelay = 10, timeUnit = TimeUnit.MINUTES)
    void removeExpired() {
        ipWindows.purge();
        evictExpiredSessions();
    }

    /** Clears in-memory IP rate-limit windows and ephemeral sessions (used in tests). */
    public void resetInMemoryGuards() {
        ipWindows.clear();
        anonymousSessions.clear();
    }

    private static List<RagCitationDto> sanitizePublicCitations(ChatBot bot, LlmService.RagRetrievalResult rag) {
        if (!bot.isPublicShowSources() || rag == null || rag.citations() == null || rag.citations().isEmpty()) {
            return List.of();
        }
        return rag.citations().stream()
                .map(c -> new RagCitationDto(c.source(), c.location(), c.snippet(), null))
                .toList();
    }

    private static long effectiveSessionTokenLimit(ChatBot bot, AppSettingService.PublicChatSettings settings) {
        if (bot.getPublicSessionTokenLimit() != null && bot.getPublicSessionTokenLimit() > 0) {
            return bot.getPublicSessionTokenLimit();
        }
        return settings.sessionTokenLimit();
    }

    private static long effectiveBotDailyTokenLimit(ChatBot bot, AppSettingService.PublicChatSettings settings) {
        if (bot.getPublicDailyTokenLimit() != null && bot.getPublicDailyTokenLimit() > 0) {
            return bot.getPublicDailyTokenLimit();
        }
        return settings.defaultBotDailyTokenLimit();
    }

    private static int effectiveMaxMessageChars(ChatBot bot, AppSettingService.PublicChatSettings settings) {
        if (bot.getPublicMaxMessageChars() != null && bot.getPublicMaxMessageChars() >= 100) {
            return Math.min(bot.getPublicMaxMessageChars(), 20_000);
        }
        return settings.maxMessageChars();
    }

    private static long estimateTokens(List<ChatMessage> history, String userMessage, LlmService.RagRetrievalResult rag) {
        long chars = userMessage != null ? userMessage.length() : 0L;
        if (history != null) {
            for (ChatMessage m : history) {
                if (m.getContent() != null) chars += m.getContent().length();
            }
        }
        if (rag != null && rag.contextText() != null) {
            chars += rag.contextText().length();
        }
        return Math.max(1L, chars / 3L);
    }

    private static long estimateTextTokens(String text) {
        if (text == null || text.isBlank()) {
            return 0L;
        }
        return Math.max(1L, text.length() / 3L);
    }

    private static List<ChatMessage> copyHistory(Deque<ChatMessage> source, int maxTurns) {
        if (maxTurns <= 0 || source.isEmpty()) {
            return List.of();
        }
        int maxItems = maxTurns * 2;
        List<ChatMessage> all = new ArrayList<>(source);
        if (all.size() <= maxItems) {
            return all;
        }
        return new ArrayList<>(all.subList(all.size() - maxItems, all.size()));
    }

    private static ChatMessage ephemeralMessage(ChatMessage.Role role, String content) {
        ChatMessage m = new ChatMessage();
        m.setRole(role);
        m.setContent(content);
        return m;
    }

    private static String sessionKey(String httpSessionId, Long botId) {
        return (httpSessionId == null ? "anon" : httpSessionId) + ":" + botId;
    }

    private static String sanitizeIp(String rawIp) {
        if (rawIp == null || rawIp.isBlank()) {
            return "unknown";
        }
        return rawIp.trim().length() > 64 ? rawIp.trim().substring(0, 64) : rawIp.trim();
    }

    private void evictExpiredSessions() {
        long cutoff = System.currentTimeMillis() - SESSION_TTL_MS;
        synchronized (anonymousSessions) {
            anonymousSessions.values().removeIf(session -> !session.answering.get() && session.lastTouchedMs < cutoff);
        }
    }

    private static final class AnonymousSession {
        final Deque<ChatMessage> history = new ArrayDeque<>();
        final java.util.concurrent.atomic.AtomicBoolean answering = new java.util.concurrent.atomic.AtomicBoolean();
        long generation = 0L;
        long tokensUsed = 0L;
        volatile long lastTouchedMs = System.currentTimeMillis();
    }
}
