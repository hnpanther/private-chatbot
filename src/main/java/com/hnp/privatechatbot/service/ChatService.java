package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.dto.RagCitationDto;
import com.hnp.privatechatbot.dto.ReplyBlock;
import com.hnp.privatechatbot.dto.ReplyFile;
import com.hnp.privatechatbot.entity.*;
import com.hnp.privatechatbot.report.ReportAnswerService;
import com.hnp.privatechatbot.repository.*;
import com.hnp.privatechatbot.util.DepartmentHierarchyUtil;
import com.hnp.privatechatbot.util.ShamsiDateUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.content.Media;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionOperations;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

/**
 * Core chat orchestration service.
 *
 * <p>Responsibilities:
 * <ul>
 *   <li>Resolving which chatbots a user is permitted to access based on department membership</li>
 *   <li>Managing conversation sessions (creation, pinning, renaming, searching, Markdown export, deletion)</li>
 *   <li>Coordinating synchronous ({@link #sendMessage}) and non-blocking streaming
 *       ({@link #prepareStreamingTurn} / {@link #finalizeStreamingTurn}) LLM conversations</li>
 *   <li>Recording grounded RAG source citations and estimated token metrics on each turn</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ChatService {

    private final ChatSessionRepository sessionRepository;
    private final ChatMessageRepository messageRepository;
    private final ChatBotRepository chatBotRepository;
    private final LlmService llmService;
    private final TransactionOperations transactions;

    private DepartmentRepository departmentRepository;
    private TokenQuotaService tokenQuotaService;
    private ChatbotDelegationService chatbotDelegationService;
    private ChatAttachmentService chatAttachmentService;
    private AttachmentRetrievalService attachmentRetrievalService;
    private ReplyExportService replyExportService;
    private SpreadsheetAnalysisService spreadsheetAnalysisService;
    private ReportAnswerService reportAnswerService;
    private WholeDocumentReader wholeDocumentReader;
    private AppSettingService appSettingService;
    private TokenUsageLedgerService usageLedger;
    private GuardrailService guardrailService;
    private com.hnp.privatechatbot.repository.UserRepository userRepository;

    @Autowired(required = false)
    public void setGuardrailService(GuardrailService guardrailService) {
        this.guardrailService = guardrailService;
    }

    @Autowired(required = false)
    public void setUserRepository(com.hnp.privatechatbot.repository.UserRepository userRepository) {
        this.userRepository = userRepository;
    }

    @Autowired(required = false)
    public void setUsageLedger(TokenUsageLedgerService usageLedger) {
        this.usageLedger = usageLedger;
    }

    @Autowired(required = false)
    public void setAppSettingService(AppSettingService appSettingService) {
        this.appSettingService = appSettingService;
    }

    @Autowired(required = false)
    public void setChatAttachmentService(ChatAttachmentService chatAttachmentService) {
        this.chatAttachmentService = chatAttachmentService;
    }

    @Autowired(required = false)
    public void setAttachmentRetrievalService(AttachmentRetrievalService attachmentRetrievalService) {
        this.attachmentRetrievalService = attachmentRetrievalService;
    }

    @Autowired(required = false)
    public void setReplyExportService(ReplyExportService replyExportService) {
        this.replyExportService = replyExportService;
    }

    @Autowired(required = false)
    public void setSpreadsheetAnalysisService(SpreadsheetAnalysisService spreadsheetAnalysisService) {
        this.spreadsheetAnalysisService = spreadsheetAnalysisService;
    }

    @Autowired(required = false)
    public void setWholeDocumentReader(WholeDocumentReader wholeDocumentReader) {
        this.wholeDocumentReader = wholeDocumentReader;
    }

    @Autowired(required = false)
    public void setReportAnswerService(ReportAnswerService reportAnswerService) {
        this.reportAnswerService = reportAnswerService;
    }

    @Autowired(required = false)
    public void setDepartmentRepository(DepartmentRepository departmentRepository) {
        this.departmentRepository = departmentRepository;
    }

    @Autowired(required = false)
    public void setTokenQuotaService(TokenQuotaService tokenQuotaService) {
        this.tokenQuotaService = tokenQuotaService;
    }

    @Autowired(required = false)
    public void setChatbotDelegationService(ChatbotDelegationService chatbotDelegationService) {
        this.chatbotDelegationService = chatbotDelegationService;
    }

    @Autowired(required = false)
    public void setChatbotAccessService(ChatbotAccessService chatbotAccessService) {
        this.chatbotAccessService = chatbotAccessService;
    }

    /** Null in unit tests, which then know only the owning department and group grants. */
    private ChatbotAccessService chatbotAccessService;

    @Value("${app.chat.history-limit:20}")
    private int historyLimit = 20;

    /** Result record carrying the session identity, LLM reply, and optional RAG source citations. */
    public record ChatResult(Long sessionId, String sessionTitle, String answer, List<RagCitationDto> citations,
                             List<ReplyBlock> blocks) {
        public ChatResult(Long sessionId, String sessionTitle, String answer, List<RagCitationDto> citations) {
            this(sessionId, sessionTitle, answer, citations, List.of());
        }

        public ChatResult(Long sessionId, String sessionTitle, String answer) {
            this(sessionId, sessionTitle, answer, Collections.emptyList());
        }
    }

    /**
     * Snapshot returned after persisting the user turn before opening an asynchronous SSE token stream.
     *
     * @param replacedMessageId earlier reply that a new one replaces. It stays until the new reply is stored
     */
    public record PreparedTurn(
            ChatBot chatBot,
            Long sessionId,
            String sessionTitle,
            String userMessage,
            List<ChatMessage> history,
            Long replacedMessageId,
            GuardrailService.Evaluation questionGuardrail
    ) {
        public PreparedTurn(ChatBot chatBot, Long sessionId, String sessionTitle, String userMessage,
                            List<ChatMessage> history, Long replacedMessageId) {
            this(chatBot, sessionId, sessionTitle, userMessage, history, replacedMessageId, null);
        }

        public PreparedTurn(ChatBot chatBot, Long sessionId, String sessionTitle, String userMessage, List<ChatMessage> history) {
            this(chatBot, sessionId, sessionTitle, userMessage, history, null, null);
        }
    }

    /** Lightweight DTO used for JSON session search results in the sidebar and quick switcher. */
    public record SessionSummaryDto(
            Long id,
            Long chatbotId,
            String chatbotName,
            String title,
            boolean pinned,
            String updatedAtShamsi
    ) {}

    /**
     * Returns all active chatbots the user is permitted to use.
     * Full system administrators see every active bot; regular users and department admins see
     * active bots belonging to their assigned departments AND any descendant sub-departments
     * (e.g. a user in {@code IT} also sees chatbots of {@code Helpdesk} under {@code IT}).
     */
    @Transactional(readOnly = true)
    public List<ChatBot> getAccessibleChatBots(User user) {
        log.debug("Fetching accessible chatbots for user={}", user.getUsername());
        if (user.hasRole("ROLE_ADMIN") || user.hasPermission(Permission.ADMIN_ALL_DEPARTMENTS)) {
            return chatBotRepository.findByActiveTrueOrderByDepartmentNameAsc();
        }
        Set<Department> effectiveDepartments = resolveEffectiveDepartments(user);
        List<ChatBot> deptBots = effectiveDepartments.isEmpty()
                ? Collections.emptyList()
                : chatBotRepository.findByDepartmentsAndActiveTrue(effectiveDepartments);
        List<ChatBot> delegatedActive = new java.util.ArrayList<>();
        if (chatbotAccessService != null) {
            delegatedActive.addAll(chatbotAccessService.usableChatBots(user, effectiveDepartments));
        }
        if (chatbotDelegationService != null) {
            chatbotDelegationService.allDelegatedChatbots(user).stream().filter(ChatBot::isActive).forEach(delegatedActive::add);
        }
        Set<Long> disabledIds = chatbotAccessService != null
                ? chatbotAccessService.disabledChatbots(user.getId())
                : Set.of();
        java.util.Map<Long, ChatBot> merged = new java.util.LinkedHashMap<>();
        for (ChatBot b : deptBots) {
            if (!disabledIds.contains(b.getId())) merged.put(b.getId(), b);
        }
        for (ChatBot b : delegatedActive) {
            if (!disabledIds.contains(b.getId())) merged.putIfAbsent(b.getId(), b);
        }
        return new java.util.ArrayList<>(merged.values());
    }

    /** Sessions for a specific user + chatbot combination, pinned first then newest activity. */
    @Transactional(readOnly = true)
    public List<ChatSession> getUserSessions(User user, ChatBot chatBot) {
        log.debug("Fetching sessions for user={}, chatbot={}", user.getUsername(), chatBot.getId());
        List<ChatSession> ordered = sessionRepository.findByUserAndChatBotOrderByPinnedDescUpdatedAtDesc(user, chatBot);
        if (ordered != null) {
            return ordered;
        }
        return sessionRepository.findByUserAndChatBotOrderByUpdatedAtDesc(user, chatBot);
    }

    @Transactional(readOnly = true)
    public List<ChatSession> getAllUserSessions(User user) {
        return sessionRepository.findByUserOrderByUpdatedAtDesc(user);
    }

    /** Ownership-checked session lookup — throws if the session does not belong to the user. */
    @Transactional(readOnly = true)
    public ChatSession getSession(Long sessionId, User user) {
        log.debug("Loading session id={} for user={}", sessionId, user.getUsername());
        return sessionRepository.findByIdAndUser(sessionId, user)
                .orElseThrow(() -> new IllegalArgumentException("Session not found: " + sessionId));
    }

    @Transactional(readOnly = true)
    public List<ChatMessage> getSessionMessages(ChatSession session) {
        log.debug("Loading messages for session id={}", session.getId());
        return messageRepository.findBySessionOrderByCreatedAtAsc(session);
    }

    /**
     * Creates a blank session with a placeholder title.
     */
    @Transactional
    public ChatSession createSession(User user, Long chatbotId) {
        log.info("Creating new session: user={}, chatbotId={}", user.getUsername(), chatbotId);
        ChatBot chatBot = chatBotRepository.findById(chatbotId)
                .orElseThrow(() -> new IllegalArgumentException("ChatBot not found: " + chatbotId));
        verifyAccess(user, chatBot);

        ChatSession session = new ChatSession();
        session.setUser(user);
        session.setChatBot(chatBot);
        session.setTitle("New conversation");
        ChatSession saved = sessionRepository.save(session);
        log.info("Session created: id={}", saved.getId());
        return saved;
    }

    /**
     * Synchronous send-message flow preserved for REST clients and existing API contracts.
     */
    public ChatResult sendMessage(User user, Long chatbotId, Long sessionId, String userMessage) {
        return sendMessage(user, chatbotId, sessionId, userMessage, null);
    }

    /**
     * Synchronous send-message flow with optional per-request reasoning toggle override.
     */
    public ChatResult sendMessage(User user,
                                  Long chatbotId,
                                  Long sessionId,
                                  String userMessage,
                                  Boolean thinkingOverride) {
        return sendMessage(user, chatbotId, sessionId, userMessage, thinkingOverride, null);
    }

    /**
     * Same as {@link #sendMessage(User, Long, Long, String, Boolean)}. {@code attachmentContext}
     * is shown to the model only. The saved user message stays {@code userMessage}.
     */
    public ChatResult sendMessage(User user,
                                  Long chatbotId,
                                  Long sessionId,
                                  String userMessage,
                                  Boolean thinkingOverride,
                                  String attachmentContext) {
        return sendMessage(user, chatbotId, sessionId, userMessage, thinkingOverride,
                attachmentContext, null, null, false);
    }

    /**
     * Same turn as {@link #sendMessage(User, Long, Long, String, Boolean, String)}.
     * When the file text does not fit, private passages are retrieved instead of cutting it.
     */
    public ChatResult sendMessage(User user,
                                  Long chatbotId,
                                  Long sessionId,
                                  String userMessage,
                                  Boolean thinkingOverride,
                                  String attachmentContext,
                                  List<String> attachmentIds,
                                  String retrievalMode,
                                  boolean oversized) {
        log.info("sendMessage: user={}, chatbotId={}, sessionId={}, messageLength={}, attachmentChars={}",
                user.getUsername(), chatbotId, sessionId, userMessage.length(),
                attachmentContext == null ? 0 : attachmentContext.length());

        // Reserve estimated turn budget atomically so simultaneous sessions cannot overspend a remaining cap (A18).
        try (var quotaRes = reserveTurnQuota(user, userMessage, attachmentContext)) {
            // Read a consistent snapshot, then return the JDBC connection before retrieval and inference.
            PreparedTurn turn = transactions.execute(status -> {
                ChatBot bot = authorizedBot(user, chatbotId, quotaRes == null);
                if (sessionId == null) {
                    return new PreparedTurn(bot, null, truncate(userMessage, 60), userMessage, List.of());
                }
                ChatSession session = ownedSession(user, sessionId, chatbotId);
                // The synchronous prompt has not been inserted yet. Reserve its place in the history window.
                List<ChatMessage> history = historyLimit <= 1 ? List.of()
                        : messageRepository.findLastNBySession(session, historyLimit - 1).reversed();
                return new PreparedTurn(bot, sessionId, session.getTitle(), userMessage, history);
            });
            ChatBot chatBot = turn.chatBot();
            List<ChatMessage> history = turn.history();
            Boolean allowedThinkingOverride = canToggleThinking(user, chatBot) ? thinkingOverride : null;

            // Phase 15 Layer 2: evaluate policy guardrails on incoming question before any LLM call.
            GuardrailService.Evaluation qEval = guardrailService != null
                    ? guardrailService.evaluateQuestion(user, chatBot, userMessage)
                    : GuardrailService.Evaluation.pass(userMessage);
            String effectiveQuestion = qEval.redacted() ? qEval.transformedText() : userMessage;

            String safeAnswer;
            List<RagCitationDto> citations;
            LlmService.RagRetrievalResult rag = null;
            String prompt = effectiveQuestion;
            if (qEval.blocked()) {
                safeAnswer = qEval.responseMessage();
                citations = List.of();
            } else {
                long llmStart = System.currentTimeMillis();
                OpenedEvidence opened = openEvidence(user, chatBot, sessionId, history, effectiveQuestion,
                        attachmentContext, attachmentIds, retrievalMode, oversized);
                rag = opened.rag();
                boolean hasFiles = oversized || (attachmentContext != null && !attachmentContext.isBlank())
                        || (attachmentIds != null && !attachmentIds.isEmpty());
                if (qEval.forceSourceOnly() && !chatBot.isDocumentsOnly()) {
                    boolean hasEv = rag != null && (rag.directAnswer() != null || rag.appendix() != null
                            || (rag.contextText() != null && !rag.contextText().isBlank()));
                    if (!hasEv && !hasFiles) {
                        rag = new LlmService.RagRetrievalResult("", List.of(),
                                "در اسناد این دستیار اطلاعاتی برای پاسخ به این سؤال پیدا نشد.");
                    }
                }
                prompt = applyCustomInstructions(user, chatBot, modelMessage(effectiveQuestion, opened.text()), guardrailService);
                List<RagCitationDto> privateCitations = opened.privateCitations();
                String answer;
                List<Media> images = visionImages(user, chatBot, sessionId, attachmentIds);
                if (rag != null) {
                    answer = images.isEmpty()
                            ? llmService.chatWithRag(chatBot, history, prompt, rag, allowedThinkingOverride)
                            : llmService.chatWithRag(chatBot, history, prompt, rag, allowedThinkingOverride, images);
                    citations = new java.util.ArrayList<>(rag.citations() == null ? List.of() : rag.citations());
                    if (!privateCitations.isEmpty()) {
                        citations.addAll(0, privateCitations);
                    }
                } else {
                    answer = llmService.chat(chatBot, history, prompt);
                    citations = new java.util.ArrayList<>(privateCitations);
                }
                safeAnswer = answer != null ? answer : "";
                if (guardrailService != null) {
                    GuardrailService.Evaluation aEval = guardrailService.evaluateAnswer(user, chatBot, safeAnswer);
                    if (aEval.blocked() || aEval.redacted()) {
                        safeAnswer = aEval.transformedText();
                    }
                }
                log.info("LLM responded: chatbotId={}, sessionId={}, user={}, latencyMs={}, answerLength={}",
                        chatbotId, sessionId, user.getUsername(),
                        System.currentTimeMillis() - llmStart, safeAnswer.length());
            }

            RichReply parser = new RichReply(chatBot);
            parser.feed(safeAnswer);
            List<ReplyBlock> blocks = parser.finish();
            final String finalAnswer = safeAnswer;
            final List<RagCitationDto> finalCitations = citations;
            final int estPromptTokens = estimatePromptTokens(history, prompt, rag);

            // Commit both messages together only after a successful response. A failed model call
            // must not leave an empty session or a duplicate prompt when a REST client retries.
            return transactions.execute(status -> {
                ChatSession session = sessionId == null
                        ? newSession(user, chatBot, effectiveQuestion)
                        : ownedSession(user, sessionId, chatbotId);
                persistUserMessage(session, effectiveQuestion);
                if ("New conversation".equals(session.getTitle())) {
                    session.setTitle(truncate(effectiveQuestion, 60));
                }
                persistAnswer(session, finalAnswer, blocks, finalCitations, estPromptTokens);
                List<RagCitationDto> visible = visibleCitations(user, chatBot, finalCitations);
                return new ChatResult(session.getId(), session.getTitle(), finalAnswer, visible, blocks);
            });
        }
    }

    /** Reserves estimated turn tokens for in-flight quota enforcement (A18). */
    public TokenQuotaService.Reservation reserveTurnQuota(User user, String userMessage, String attachmentContext) {
        if (tokenQuotaService == null || user == null) {
            return null;
        }
        long estimate = Math.max(256L, estimateTokens(userMessage) + estimateTokens(attachmentContext) + 256L);
        return tokenQuotaService.reserveQuota(user, estimate);
    }

    /** Validate access and token limits before either transport starts model work. */
    private ChatBot authorizedBot(User user, Long chatbotId) {
        return authorizedBot(user, chatbotId, true);
    }

    /** Validate access and optionally token limits (skipping redundant SUM queries when quota was already reserved). */
    private ChatBot authorizedBot(User user, Long chatbotId, boolean checkQuota) {
        ChatBot bot = chatBotRepository.findById(chatbotId)
                .orElseThrow(() -> new IllegalArgumentException("ChatBot not found: " + chatbotId));
        verifyAccess(user, bot);
        if (checkQuota && tokenQuotaService != null) {
            tokenQuotaService.enforceQuota(user);
        }
        return bot;
    }

    /** Prevent a request for one assistant from using another assistant's conversation history. */
    private ChatSession ownedSession(User user, Long sessionId, Long chatbotId) {
        ChatSession session = getSession(sessionId, user);
        if (!chatbotId.equals(session.getChatBot().getId())) {
            throw new IllegalArgumentException("Session does not belong to the requested chatbot");
        }
        return session;
    }

    /** Create the session in the same transaction as the first user message. */
    private ChatSession newSession(User user, ChatBot bot, String prompt) {
        ChatSession session = new ChatSession();
        session.setUser(user);
        session.setChatBot(bot);
        session.setTitle(truncate(prompt, 60));
        return sessionRepository.save(session);
    }

    /**
     * Step 1 of SSE streaming: validates access, creates or loads the session, persists the user turn
     * (or names the last assistant reply as replaceable when {@code regenerateLast} is true), and commits the short
     * database transaction so no JDBC connection is held open during LLM token generation.
     */
    @Transactional
    public PreparedTurn prepareStreamingTurn(User user,
                                             Long chatbotId,
                                             Long sessionId,
                                             String userMessage,
                                             boolean regenerateLast) {
        return prepareStreamingTurn(user, chatbotId, sessionId, userMessage, regenerateLast, true);
    }

    /** Step 1 of SSE streaming with optional redundant-quota skip when {@link #reserveTurnQuota} already ran. */
    @Transactional
    public PreparedTurn prepareStreamingTurn(User user,
                                             Long chatbotId,
                                             Long sessionId,
                                             String userMessage,
                                             boolean regenerateLast,
                                             boolean checkQuota) {
        ChatBot chatBot = authorizedBot(user, chatbotId, checkQuota);
        if (regenerateLast) requireAdvancedTools(user, chatBot);

        // Evaluate question guardrails BEFORE persisting so raw PII is never saved to PostgreSQL (Sec #3).
        GuardrailService.Evaluation qEval = null;
        String sanitizedMessage = userMessage;
        if (!regenerateLast && guardrailService != null) {
            qEval = guardrailService.evaluateQuestion(user, chatBot, userMessage);
            if (qEval.redacted()) {
                sanitizedMessage = qEval.transformedText();
            } else if (qEval.blocked()) {
                sanitizedMessage = "[درخواست مسدودشده توسط سیاست‌های حفاظتی]";
            }
        }

        ChatSession session = sessionId == null
                ? newSession(user, chatBot, sanitizedMessage)
                : ownedSession(user, sessionId, chatbotId);

        String effectiveUserMessage = sanitizedMessage;
        Long replaced = null;
        if (regenerateLast && sessionId != null) {
            // Load only the last 2 messages instead of materializing the full conversation transcript (A31).
            List<ChatMessage> tailDesc = messageRepository.findLastNBySession(session, 2);
            List<ChatMessage> recent = new java.util.ArrayList<>(tailDesc == null ? List.of() : tailDesc);
            Collections.reverse(recent);
            if (!recent.isEmpty() && recent.getLast().getRole() == ChatMessage.Role.ASSISTANT) {
                // Kept until a new reply exists, because the model may fail or the user may stop it.
                replaced = recent.removeLast().getId();
            }
            if (!recent.isEmpty() && recent.getLast().getRole() == ChatMessage.Role.USER) {
                effectiveUserMessage = recent.getLast().getContent();
                if (guardrailService != null) {
                    qEval = guardrailService.evaluateQuestion(user, chatBot, effectiveUserMessage);
                    if (qEval.redacted()) {
                        effectiveUserMessage = qEval.transformedText();
                    }
                }
            } else {
                persistUserMessage(session, effectiveUserMessage);
            }
        } else {
            persistUserMessage(session, effectiveUserMessage);
        }

        if ("New conversation".equals(session.getTitle())) {
            session.setTitle(truncate(effectiveUserMessage, 60));
        }
        session.setUpdatedAt(LocalDateTime.now());
        sessionRepository.save(session);

        List<ChatMessage> history = loadRecentHistoryExcludingLatestUserTurn(session, effectiveUserMessage, replaced);
        return new PreparedTurn(chatBot, session.getId(), session.getTitle(), effectiveUserMessage, history, replaced, qEval);
    }

    /** Step 2 for a regenerated reply: stores the new reply and removes the one it replaces in the same transaction. */
    @Transactional
    public ChatMessage finalizeStreamingTurn(PreparedTurn turn, User user, String fullAnswer, List<RagCitationDto> citations,
                                             int estimatedInputTokens, List<ReplyBlock> blocks) {
        int tokens = estimatedInputTokens;
        if (turn.replacedMessageId() != null) {
            ChatMessage old = messageRepository.findOwnedByUser(turn.replacedMessageId(), user).orElse(null);
            if (old != null) {
                // Used tokens stay used. Without this, repeating a reply would refill the quota of the day.
                if (old.getCreatedAt() != null && old.getCreatedAt().toLocalDate().equals(java.time.LocalDate.now())) {
                    tokens += count(old.getInputTokens()) + count(old.getOutputTokens());
                }
                messageRepository.delete(old);
            }
        }
        return finalizeStreamingTurn(turn.sessionId(), user, fullAnswer, citations, tokens, blocks);
    }

    private static int count(Integer tokens) {
        return tokens == null ? 0 : tokens;
    }

    /**
     * Records token consumption of a failed or aborted regeneration without deleting or overwriting
     * the intact previous assistant reply (A12, A17).
     */
    @Transactional
    public void recordFailedRegenerationUsage(PreparedTurn turn, User user, int inputTokens, int outputTokens) {
        if (usageLedger != null && user != null) {
            Long botId = turn.chatBot() != null ? turn.chatBot().getId() : null;
            usageLedger.record(user.getId(), botId, turn.sessionId(),
                    TokenUsageLedgerService.CALL_FAILED_STREAM, inputTokens, outputTokens, true);
        }
    }

    /**
     * Stores the tokens of a turn that read a long document and then produced no reply, so that stopping it does not
     * bypass the quota. A reply that should have been replaced stays and carries them.
     */
    @Transactional
    public void recordUnansweredReading(PreparedTurn turn, User user, int readChars) {
        if (readChars <= 0) return;
        int tokens = Math.max(1, readChars / 3);
        if (usageLedger != null && user != null) {
            Long botId = turn.chatBot() != null ? turn.chatBot().getId() : null;
            usageLedger.record(user.getId(), botId, turn.sessionId(),
                    TokenUsageLedgerService.CALL_UNANSWERED_READING, tokens, 0, true);
        }
        ChatMessage old = turn.replacedMessageId() == null ? null
                : messageRepository.findOwnedByUser(turn.replacedMessageId(), user).orElse(null);
        if (old != null) {
            old.setInputTokens(count(old.getInputTokens()) + tokens);
            return;
        }
        ChatSession session = sessionRepository.findByIdAndUser(turn.sessionId(), user).orElse(null);
        if (session != null) persistAnswer(session, "پاسخ پیش از کامل شدن متوقف شد.", List.of(), List.of(), tokens);
    }

    /**
     * Step 2 of SSE streaming: persists the completed (or user-aborted partial) assistant turn
     * together with grounded RAG source citations and token metrics.
     */
    @Transactional
    public ChatMessage finalizeStreamingTurn(Long sessionId,
                                             User user,
                                             String fullAnswer,
                                             List<RagCitationDto> citations,
                                             int estimatedInputTokens,
                                             List<ReplyBlock> blocks) {
        ChatSession session = sessionRepository.findByIdAndUser(sessionId, user)
                .orElseThrow(() -> new IllegalArgumentException("Session not found: " + sessionId));

        return persistAnswer(session, fullAnswer, blocks, citations, estimatedInputTokens);
    }

    /** Both transports update a managed session and store the same token and citation metadata. */
    private ChatMessage persistAnswer(ChatSession session, String fullAnswer, List<ReplyBlock> blocks,
                                      List<RagCitationDto> citations, int estimatedInputTokens) {
        ChatMessage assistantMsg = new ChatMessage();
        assistantMsg.setSession(session);
        assistantMsg.setRole(ChatMessage.Role.ASSISTANT);
        assistantMsg.setContent(fullAnswer);
        assistantMsg.setRichBlocks(RichReply.serialize(blocks));
        int inTokens = Math.max(1, estimatedInputTokens);
        int outTokens = estimateTokens(fullAnswer);
        assistantMsg.setInputTokens(inTokens);
        assistantMsg.setOutputTokens(outTokens);
        assistantMsg.setRagSources(RagCitationDto.toJson(citations));
        ChatMessage saved = messageRepository.save(assistantMsg);

        if (usageLedger != null && session.getUser() != null) {
            Long botId = session.getChatBot() != null ? session.getChatBot().getId() : null;
            usageLedger.record(session.getUser().getId(), botId, session.getId(),
                    TokenUsageLedgerService.CALL_CHAT, inTokens, outTokens, true);
        }

        session.setUpdatedAt(LocalDateTime.now());
        return saved;
    }

    /** Renames an existing conversation owned by the user (re-verifying current chatbot access). */
    @Transactional
    public ChatSession renameSession(Long sessionId, User user, String newTitle) {
        if (newTitle == null || newTitle.isBlank()) {
            throw new IllegalArgumentException("Session title cannot be empty");
        }
        ChatSession session = getSession(sessionId, user);
        verifyAccess(user, session.getChatBot());
        requireAdvancedTools(user, session.getChatBot());
        session.setTitle(truncate(newTitle.trim(), 120));
        session.setUpdatedAt(LocalDateTime.now());
        return sessionRepository.save(session);
    }

    /**
     * Authorizes a temporary (non-persisted) chat turn without creating any {@link ChatSession}
     * or {@link ChatMessage} rows in the database (Phase 12).
     */
    @Transactional(readOnly = true)
    public PreparedTurn prepareTemporaryTurn(User user,
                                             Long chatbotId,
                                             String userMessage,
                                             List<com.hnp.privatechatbot.dto.ChatRequest.TemporaryTurn> rawHistory) {
        return prepareTemporaryTurn(user, chatbotId, userMessage, rawHistory, true);
    }

    @Transactional(readOnly = true)
    public PreparedTurn prepareTemporaryTurn(User user,
                                             Long chatbotId,
                                             String userMessage,
                                             List<com.hnp.privatechatbot.dto.ChatRequest.TemporaryTurn> rawHistory,
                                             boolean checkQuota) {
        ChatBot chatBot = authorizedBot(user, chatbotId, checkQuota);
        GuardrailService.Evaluation qEval = guardrailService != null
                ? guardrailService.evaluateQuestion(user, chatBot, userMessage)
                : null;
        String effectiveMsg = (qEval != null && qEval.redacted()) ? qEval.transformedText() : userMessage;
        List<ChatMessage> history = new ArrayList<>();
        if (rawHistory != null) {
            int start = Math.max(0, rawHistory.size() - Math.min(historyLimit, 12));
            for (int i = start; i < rawHistory.size(); i++) {
                var item = rawHistory.get(i);
                if (item == null || item.getContent() == null || item.getContent().isBlank()) continue;
                String content = item.getContent().trim();
                if (content.length() > 20_000) {
                    content = content.substring(0, 20_000);
                }
                if (guardrailService != null) {
                    var hEval = guardrailService.evaluateQuestion(user, chatBot, content);
                    if (hEval.blocked()) continue;
                    if (hEval.redacted()) content = hEval.transformedText();
                }
                ChatMessage msg = new ChatMessage();
                msg.setRole("ASSISTANT".equalsIgnoreCase(item.getRole()) ? ChatMessage.Role.ASSISTANT : ChatMessage.Role.USER);
                msg.setContent(content);
                history.add(msg);
            }
        }
        return new PreparedTurn(chatBot, null, "گفتگوی موقت", effectiveMsg, history, null, qEval);
    }

    /** Records immutable token usage for a temporary chat turn without persisting conversation content (Phase 12, A17). */
    @Transactional
    public void recordTemporaryTurnUsage(User user, ChatBot bot, int promptTokens, int outputTokens) {
        if (usageLedger != null && user != null) {
            usageLedger.record(user.getId(), bot != null ? bot.getId() : null, null,
                    TokenUsageLedgerService.CALL_CHAT, promptTokens, outputTokens, true);
        }
    }

    /** Updates the authenticated user's personal custom response instructions (Phase 12, max 1000 chars). */
    @Transactional
    public String updateCustomInstructions(User user, String rawInstructions) {
        if (user == null || user.getId() == null) {
            throw new IllegalArgumentException("کاربر معتبر نیست.");
        }
        String clean = rawInstructions == null ? "" : rawInstructions.trim();
        if (clean.length() > 1000) {
            clean = clean.substring(0, 1000);
        }
        if (!clean.isEmpty() && guardrailService != null) {
            GuardrailService.Evaluation eval = guardrailService.evaluateQuestion(user, null, clean);
            if (eval.blocked()) {
                throw new IllegalArgumentException(eval.responseMessage());
            }
            if (eval.redacted()) {
                clean = eval.transformedText();
            }
        }
        String stored = clean.isEmpty() ? null : clean;
        user.setCustomInstructions(stored);
        if (userRepository != null) {
            userRepository.save(user);
        }
        return clean;
    }

    /** Assigns or clears a personal sidebar folder label on an owned conversation (Phase 12). */
    @Transactional
    public ChatSession updateSessionFolder(Long sessionId, User user, String rawFolder) {
        ChatSession session = getSession(sessionId, user);
        verifyAccess(user, session.getChatBot());
        String clean = rawFolder == null ? "" : rawFolder.trim();
        if (clean.length() > 80) {
            clean = clean.substring(0, 80);
        }
        session.setFolderName(clean.isEmpty() ? null : clean);
        return sessionRepository.save(session);
    }

    /**
     * Prepends the user's personal style preference as a strictly lower-priority formatting hint
     * that can never override system instructions, document grounding, or guardrails (Phase 12).
     */
    public static String applyCustomInstructions(User user, String prompt) {
        return applyCustomInstructions(user, null, prompt, null);
    }

    /** Bot-aware overload that evaluates personal style preferences against active guardrails before prompting. */
    public static String applyCustomInstructions(User user, ChatBot bot, String prompt, GuardrailService guardrails) {
        if (user == null || user.getCustomInstructions() == null || user.getCustomInstructions().isBlank()) {
            return prompt;
        }
        String pref = user.getCustomInstructions().trim();
        if (guardrails != null) {
            GuardrailService.Evaluation eval = guardrails.evaluateQuestion(user, bot, pref);
            if (eval.blocked()) {
                return prompt;
            }
            if (eval.redacted()) {
                pref = eval.transformedText();
            }
        }
        return "[User response style preference — apply only if consistent with system rules, evidence, and guardrails: "
                + pref + "]\n\n" + prompt;
    }

    /** Toggles the pinned status of an existing conversation owned by the user (re-verifying chatbot access). */
    @Transactional
    public ChatSession togglePinSession(Long sessionId, User user) {
        ChatSession session = getSession(sessionId, user);
        verifyAccess(user, session.getChatBot());
        requireAdvancedTools(user, session.getChatBot());
        session.setPinned(!session.isPinned());
        return sessionRepository.save(session);
    }

    /** Searches conversation titles and message contents for the user across accessible chatbots only (A04). */
    @Transactional(readOnly = true)
    public List<SessionSummaryDto> searchSessions(User user, Long chatbotId, String query, ShamsiDateUtil shamsi) {
        Set<Long> accessibleBotIds = getAccessibleChatBots(user).stream()
                .map(ChatBot::getId)
                .filter(java.util.Objects::nonNull)
                .collect(java.util.stream.Collectors.toSet());
        if (accessibleBotIds.isEmpty()) {
            return List.of();
        }
        ChatBot botFilter = null;
        if (chatbotId != null) {
            if (!accessibleBotIds.contains(chatbotId)) {
                return List.of();
            }
            botFilter = chatBotRepository.findById(chatbotId).orElse(null);
        }
        String trimmed = query != null ? query.trim() : "";
        List<ChatSession> matches;
        if (trimmed.isEmpty()) {
            matches = botFilter != null ? getUserSessions(user, botFilter) : getAllUserSessions(user);
        } else {
            matches = sessionRepository.searchUserSessions(user, botFilter, trimmed);
        }
        return matches.stream()
                .filter(s -> s.getChatBot() != null && accessibleBotIds.contains(s.getChatBot().getId()))
                .limit(30)
                .map(s -> new SessionSummaryDto(
                        s.getId(),
                        s.getChatBot().getId(),
                        s.getChatBot().getName(),
                        s.getTitle(),
                        s.isPinned(),
                        shamsi != null ? shamsi.format(s.getUpdatedAt()) : ""
                ))
                .toList();
    }

    /**
     * Builds an Excel workbook or a Persian PDF from one saved assistant message.
     * The caller receives bytes only. No generated file is stored, and the model is not called again.
     */
    @Transactional(readOnly = true)
    public ReplyFile exportReply(User user, Long messageId, String format, Integer blockIndex) {
        return exportReply(user, messageId, format, blockIndex, java.util.Collections.emptyMap());
    }

    /**
     * Exports a saved assistant reply as XLSX or Persian PDF. Embedded visual PNGs are accepted
     * only when the caller holds {@link com.hnp.privatechatbot.entity.Permission#CHAT_DOWNLOAD_VISUAL}.
     */
    @Transactional(readOnly = true)
    public ReplyFile exportReply(User user, Long messageId, String format, Integer blockIndex,
                                 java.util.Map<Integer, byte[]> visualImages) {
        ChatMessage message = messageRepository.findOwnedByUser(messageId, user)
                .orElseThrow(() -> new IllegalArgumentException("پاسخ پیدا نشد"));
        // Enforce current chatbot access before exporting saved replies (A04).
        verifyAccess(user, message.getSession().getChatBot());
        if (message.getRole() != ChatMessage.Role.ASSISTANT) {
            throw new IllegalArgumentException("فقط پاسخ ذخیره‌شده قابل دریافت است");
        }
        String visible = message.getDisplayContent();
        if (visible == null || visible.isBlank() || "پاسخ نهایی از مدل دریافت نشد.".equals(visible)) {
            throw new IllegalArgumentException("این پاسخ کامل نیست و قابل دریافت نیست");
        }
        if (replyExportService == null) {
            throw new IllegalStateException("Reply export is not available");
        }
        String blocks = RichReply.displayBlocks(message.getSession().getChatBot(), message);
        java.util.Map<Integer, byte[]> allowedImages =
                (visualImages != null && !visualImages.isEmpty()
                        && hasPermissionForChatBot(user, message.getSession().getChatBot(),
                                com.hnp.privatechatbot.entity.Permission.CHAT_DOWNLOAD_VISUAL))
                        ? visualImages
                        : java.util.Collections.emptyMap();
        return replyExportService.render(message.getId(), format, blockIndex, visible, blocks, allowedImages);
    }

    /** Exports an entire conversation session into a clean, RTL-friendly Markdown transcript. */
    @Transactional(readOnly = true)
    public String exportSessionMarkdown(Long sessionId, User user, ShamsiDateUtil shamsi) {
        ChatSession session = getSession(sessionId, user);
        verifyAccess(user, session.getChatBot());
        requireAdvancedTools(user, session.getChatBot());
        List<ChatMessage> messages = messageRepository.findBySessionOrderByCreatedAtAsc(session);

        StringBuilder md = new StringBuilder();
        md.append("# ").append(session.getTitle() != null ? session.getTitle() : "مکالمه").append("\n\n");
        md.append("- **چت‌بات:** ").append(session.getChatBot().getName()).append("\n");
        if (session.getChatBot().getDepartment() != null) {
            md.append("- **واحد سازمانی:** ").append(session.getChatBot().getDepartment().getName()).append("\n");
        }
        if (shamsi != null) {
            md.append("- **تاریخ ایجاد:** ").append(shamsi.format(session.getCreatedAt())).append("\n");
        }
        md.append("\n---\n\n");

        for (ChatMessage msg : messages) {
            String roleHeader = msg.getRole() == ChatMessage.Role.USER
                    ? "### کاربر"
                    : "### " + session.getChatBot().getName();
            String time = shamsi != null ? " (" + shamsi.format(msg.getCreatedAt()) + ")" : "";
            md.append(roleHeader).append(time).append("\n\n");
            md.append(msg.getDisplayContent() != null ? msg.getDisplayContent() : "").append("\n\n");

            List<RagCitationDto> citations = presentCitations(user, session.getChatBot(), msg.getRagSources());
            if (!citations.isEmpty()) {
                md.append("> **منابع بازیابی‌شده (RAG):** ");
                for (int i = 0; i < citations.size(); i++) {
                    RagCitationDto c = citations.get(i);
                    if (i > 0) md.append(" ، ");
                    md.append("`").append(c.source());
                    if (c.location() != null && !c.location().isBlank()) {
                        md.append(" (").append(c.location()).append(")");
                    }
                    md.append("`");
                }
                md.append("\n\n");
            }
            md.append("---\n\n");
        }
        return md.toString();
    }

    /**
     * Deletes a user's conversation according to the configured archive retention policy:
     * <ul>
     *   <li>{@code 0}: hard-deletes the session, its messages, and its private attachments immediately.</li>
     *   <li>{@code -1} or {@code >= 1}: soft-deletes the session into the {@code ROLE_ADMIN}-only archive
     *       so it disappears from the user's workspace while remaining auditable until purged.</li>
     * </ul>
     */
    @Transactional
    public void deleteSession(Long sessionId, User user) {
        log.info("Deleting session id={} for user={}", sessionId, user.getUsername());
        ChatSession session = sessionRepository.findByIdAndUser(sessionId, user)
                .orElseThrow(() -> new IllegalArgumentException("Session not found: " + sessionId));
        int retentionDays = appSettingService != null ? appSettingService.getChatArchiveRetentionDays() : 0;
        if (retentionDays == 0) {
            if (chatAttachmentService != null) {
                chatAttachmentService.deleteForSession(session);
            }
            messageRepository.deleteBySession(session);
            if (session.getMessages() != null) {
                session.getMessages().clear();
            }
            sessionRepository.delete(session);
            log.info("Session permanently deleted immediately (archive retention=0): id={}, user={}",
                    sessionId, user.getUsername());
            return;
        }
        session.setArchivedAt(LocalDateTime.now());
        session.setArchivedBy(user.getUsername());
        session.setPinned(false);
        sessionRepository.save(session);
        log.info("Session archived (soft-deleted): id={}, user={}, retentionDays={}",
                sessionId, user.getUsername(), retentionDays);
    }

    /**
     * Permanently deletes a single already-archived conversation together with its messages and private attachments.
     * Used by the nightly retention job and by {@code ROLE_ADMIN} manual archive cleanup.
     *
     * @return {@code true} if the archived session existed and was deleted, {@code false} if already gone
     */
    @Transactional
    public boolean permanentlyDeleteArchivedSession(Long sessionId, String actor) {
        ChatSession session = sessionRepository.findById(sessionId).orElse(null);
        if (session == null) {
            return false;
        }
        if (!session.isArchived()) {
            throw new IllegalStateException("تنها مکالمات موجود در آرشیو حذف‌شده‌ها قابل پاک‌سازی دائمی هستند");
        }
        if (chatAttachmentService != null) {
            chatAttachmentService.deleteForSession(session);
        }
        messageRepository.deleteBySession(session);
        if (session.getMessages() != null) {
            session.getMessages().clear();
        }
        sessionRepository.delete(session);
        log.info("Archived session permanently purged: id={}, actor={}", sessionId, actor);
        return true;
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private void persistUserMessage(ChatSession session, String userMessage) {
        ChatMessage userMsg = new ChatMessage();
        userMsg.setSession(session);
        userMsg.setRole(ChatMessage.Role.USER);
        userMsg.setContent(userMessage);
        userMsg.setInputTokens(estimateTokens(userMessage));
        messageRepository.save(userMsg);
    }

    private List<ChatMessage> loadRecentHistoryExcludingLatestUserTurn(ChatSession session, String userMessage, Long replaced) {
        List<ChatMessage> history = messageRepository.findLastNBySession(session, Math.max(1, historyLimit));
        if (history == null || history.isEmpty()) {
            return Collections.emptyList();
        }
        List<ChatMessage> mutable = new java.util.ArrayList<>(history);
        mutable.removeIf(message -> replaced != null && replaced.equals(message.getId()));
        Collections.reverse(mutable);
        if (!mutable.isEmpty()
                && mutable.getLast().getRole() == ChatMessage.Role.USER
                && userMessage.equals(mutable.getLast().getContent())) {
            mutable.removeLast();
        }
        return mutable;
    }

    /**
     * Expands the user's directly assigned departments to include all active descendant sub-departments
     * when {@link DepartmentRepository} is wired in the Spring context.
     */
    private Set<Department> resolveEffectiveDepartments(User user) {
        if (user == null || user.getDepartments() == null || user.getDepartments().isEmpty()) {
            return Collections.emptySet();
        }
        if (departmentRepository == null) {
            return user.getDepartments();
        }
        return DepartmentHierarchyUtil.expandWithDescendants(
                user.getDepartments(), departmentRepository.findAll(), true);
    }

    /** Chatbot-aware permission evaluation: department-manager chat rights apply only on managed chatbots. */
    public boolean hasPermissionForChatBot(User user, ChatBot bot, Permission permission) {
        if (user == null || permission == null) return false;
        if (chatbotAccessService != null && bot != null) {
            return chatbotAccessService.hasPermissionForChatBot(user, bot, permission);
        }
        return user.hasPermission(permission);
    }

    /** Export, rename, pin and regenerate are offered only with this permission, so the server asks for it as well. */
    private void requireAdvancedTools(User user, ChatBot bot) {
        if (!hasPermissionForChatBot(user, bot, Permission.CHAT_ADVANCED_TOOLS)) {
            throw new SecurityException("گروه شما اجازهٔ استفاده از این ابزار را در این چت‌بات ندارد.");
        }
    }

    /** Throws {@link SecurityException} if a non-admin user tries to use a chatbot outside their effective department hierarchy. */
    public void verifyAccess(User user, ChatBot chatBot) {
        if (!chatBot.isActive()) {
            throw new SecurityException("این چت‌بات غیرفعال است.");
        }
        if (!user.hasPermission(Permission.CHAT_USE)) {
            throw new SecurityException("گروه شما اجازهٔ گفتگو با چت‌بات را ندارد.");
        }
        if (user.hasRole("ROLE_ADMIN") || user.hasPermission(Permission.ADMIN_ALL_DEPARTMENTS)) {
            return;
        }
        if (chatbotAccessService != null && chatbotAccessService.disabledChatbots(user.getId()).contains(chatBot.getId())) {
            log.warn("Access explicitly disabled: user={} blocked from chatbot={}", user.getUsername(), chatBot.getId());
            throw new SecurityException("دسترسی شما به این چت‌بات توسط مدیر غیرفعال شده است.");
        }
        Set<Department> effectiveDepartments = resolveEffectiveDepartments(user);
        boolean hasAccess = chatBot.getDepartment() != null && effectiveDepartments.stream()
                .anyMatch(d -> d.getId().equals(chatBot.getDepartment().getId()));
        if (!hasAccess && chatbotAccessService != null) {
            hasAccess = chatbotAccessService.usableChatBots(user, effectiveDepartments).stream()
                    .anyMatch(b -> b.getId().equals(chatBot.getId()));
        }
        if (!hasAccess && chatbotDelegationService != null) {
            hasAccess = chatbotDelegationService.allDelegatedChatbots(user).stream()
                    .anyMatch(b -> b.getId().equals(chatBot.getId()));
        }
        if (!hasAccess) {
            log.warn("Access denied: user={} tried to access chatbot={} (department={})",
                    user.getUsername(), chatBot.getId(),
                    chatBot.getDepartment() != null ? chatBot.getDepartment().getName() : "none");
            throw new SecurityException("Access denied to chatbot: " + chatBot.getId());
        }
    }

    /** File text that fits, or private passages when it does not. The model message is built from {@code text}. */
    public record OpenedEvidence(String text, LlmService.RagRetrievalResult rag, List<RagCitationDto> privateCitations) {}

    /**
     * Keeps a short file inline. A file that does not fit is read from the private corpus.
     * Organizational retrieval is omitted only for attachments-only mode.
     */
    public OpenedEvidence openEvidence(User user, ChatBot chatBot, Long sessionId, List<ChatMessage> history,
                                       String question, String inline, List<String> attachmentIds,
                                       String retrievalMode, boolean oversized) {
        return openEvidence(user, chatBot, sessionId, history, question, inline, attachmentIds, retrievalMode, oversized,
                WholeDocumentReader.Progress.NONE);
    }

    /** {@code progress} is informed while a long document is read part by part. */
    public OpenedEvidence openEvidence(User user, ChatBot chatBot, Long sessionId, List<ChatMessage> history,
                                       String question, String inline, List<String> attachmentIds,
                                       String retrievalMode, boolean oversized, WholeDocumentReader.Progress progress) {
        boolean files = oversized || (inline != null && !inline.isBlank())
                || (attachmentIds != null && !attachmentIds.isEmpty());
        LlmService.RagRetrievalResult smallTalk = files ? null : DocumentsOnlyPolicy.smallTalk(chatBot, question);
        if (smallTalk != null) {
            return new OpenedEvidence("", smallTalk, List.of());
        }
        OpenedEvidence found = collectEvidence(user, chatBot, sessionId, history, question, inline, attachmentIds,
                retrievalMode, oversized, progress);
        return new OpenedEvidence(found.text(), DocumentsOnlyPolicy.enforce(chatBot, found.rag(), files), found.privateCitations());
    }

    /** Database reports first, then verified spreadsheet figures, documents and private files. */
    private OpenedEvidence collectEvidence(User user, ChatBot chatBot, Long sessionId, List<ChatMessage> history,
                                           String question, String inline, List<String> attachmentIds,
                                           String retrievalMode, boolean oversized, WholeDocumentReader.Progress progress) {
        // A file sent with this message is the subject of the question. Otherwise an approved report comes first.
        boolean filesInTurn = attachmentIds != null && !attachmentIds.isEmpty();
        if (reportAnswerService != null && !filesInTurn
                && RetrievalMode.parse(retrievalMode) != RetrievalMode.ATTACHMENTS_ONLY) {
            LlmService.RagRetrievalResult report = reportAnswerService.answer(user, chatBot, history, question);
            if (report != null) {
                return new OpenedEvidence("", report, List.of());
            }
        }
        if (spreadsheetAnalysisService != null) {
            String verified = spreadsheetAnalysisService.verifiedAnswer(user, chatBot.getId(), sessionId, attachmentIds, question);
            if (verified != null) {
                return new OpenedEvidence("", new LlmService.RagRetrievalResult("", List.of(), verified), List.of());
            }
        }
        boolean filesPresent = oversized
                || (inline != null && !inline.isBlank())
                || (attachmentIds != null && !attachmentIds.isEmpty());
        boolean org = useOrganizationalRag(chatBot, retrievalMode, filesPresent);
        java.util.Set<Long> allowed = org && chatbotAccessService != null ? chatbotAccessService.allowedDocuments(user, chatBot) : null;
        LlmService.RagRetrievalResult rag = org
                ? LlmService.RagRetrievalResult.withFiles(allowed == null ? llmService.retrieveRag(chatBot, history, question)
                        : llmService.retrieveRag(chatBot, history, question, allowed), inline)
                : LlmService.RagRetrievalResult.empty();
        boolean canViewSources = hasPermissionForChatBot(user, chatBot, Permission.CHAT_VIEW_CITATIONS);
        if (org && !filesPresent && wholeDocumentReader != null) {
            rag = wholeDocumentReader.read(chatBot, history, question, rag, !canViewSources, progress);
        }
        if (rag != null && !canViewSources) {
            rag = rag.withoutSources();
        }
        AttachmentTooLargeException tooBig = oversized
                ? new AttachmentTooLargeException(inline == null ? 0 : inline.length(), 0)
                : null;
        if (tooBig == null && chatAttachmentService != null) {
            try {
                chatAttachmentService.requireTurnFits(inline, history, question,
                        rag == null ? null : rag.contextText(), llmService.contextTokensFor(chatBot));
            } catch (AttachmentTooLargeException ex) {
                tooBig = ex;
            }
        }
        if (tooBig == null) {
            return new OpenedEvidence(inline, rag, List.of());
        }
        if (attachmentRetrievalService == null) {
            throw tooBig;
        }
        var selection = attachmentRetrievalService.retrieve(user, sessionId, chatBot.getId(), attachmentIds,
                RetrievalMode.parse(retrievalMode), question, retrievalQuery(question, history),
                attachmentRetrievalService.room(question, history, rag == null ? null : rag.contextText(),
                        llmService.contextTokensFor(chatBot)));
        boolean orgEmpty = rag == null || rag.contextText() == null || rag.contextText().isBlank();
        if (selection.directAnswer() != null && orgEmpty) {
            return new OpenedEvidence("", new LlmService.RagRetrievalResult("", selection.citations(), selection.directAnswer()),
                    List.of());
        }
        if (selection.directAnswer() != null) {
            return new OpenedEvidence(selection.directAnswer(), rag, selection.citations());
        }
        return new OpenedEvidence(materializeSections(user, sessionId, chatBot, selection), rag, selection.citations());
    }

    /** Empty unless this user may send images and the chatbot model is on the vision allowlist. */
    private List<Media> visionImages(User user, ChatBot bot, Long sessionId, List<String> attachmentIds) {
        if (chatAttachmentService == null) {
            return List.of();
        }
        List<Media> loaded = chatAttachmentService.visionMedia(user, bot, sessionId, attachmentIds);
        return loaded == null ? List.of() : loaded;
    }

    /** Organizational search stays on for ordinary turns. Attachments-only NEVER widens into organizational RAG (A21). */
    private static boolean useOrganizationalRag(ChatBot bot, String mode, boolean filesPresent) {
        RetrievalMode parsed = RetrievalMode.parse(mode);
        if (parsed == RetrievalMode.ATTACHMENTS_ONLY) {
            return false;
        }
        if (!filesPresent && parsed != RetrievalMode.COMBINED) {
            return bot.isRagEnabled();
        }
        return parsed.organizational(bot.isRagEnabled());
    }

    /** The current question decides identity and summaries. A few earlier user turns add keywords. */
    private static String retrievalQuery(String question, List<ChatMessage> history) {
        StringBuilder query = new StringBuilder(question == null ? "" : question);
        if (history == null) {
            return query.toString();
        }
        int added = 0;
        for (int i = history.size() - 1; i >= 0 && added < 3; i--) {
            ChatMessage message = history.get(i);
            if (message.getRole() == ChatMessage.Role.USER && message.getContent() != null && !message.getContent().isBlank()) {
                query.append(' ').append(message.getContent());
                added++;
            }
        }
        return query.toString();
    }

    /** One model call per section. A failed section is named and does not discard the others. Records usage in the ledger (A17). */
    private String materializeSections(User user, Long sessionId, ChatBot bot, AttachmentRanking.Selection selection) {
        if (selection.batches() == null || selection.batches().isEmpty()) {
            return selection.evidence();
        }
        StringBuilder out = new StringBuilder();
        int section = 1;
        for (String batch : selection.batches()) {
            String sectionPrompt = "Summarize only this private section in the user's language. "
                    + "Do not add facts that are not written here.\n\n" + batch;
            try {
                String part = llmService.chatWithRag(bot, List.of(),
                        sectionPrompt,
                        LlmService.RagRetrievalResult.empty(), false);
                if (usageLedger != null && user != null) {
                    usageLedger.record(user.getId(), bot != null ? bot.getId() : null, sessionId,
                            TokenUsageLedgerService.CALL_SECTION_SUMMARY,
                            estimateTokens(sectionPrompt), estimateTokens(part), true);
                }
                if (part != null && !part.isBlank()) {
                    out.append(part.strip()).append("\n\n");
                }
            } catch (RuntimeException ex) {
                log.warn("Private section {} could not be summarized", section);
                out.append("بخش ").append(section).append(" خلاصه نشد.\n\n");
            }
            section++;
        }
        if (selection.coverage() != null && !selection.coverage().isBlank()) {
            out.append(selection.coverage());
        }
        return out.toString().strip();
    }

    /** Saved citations, with private previews removed once their file is gone. */
    public List<RagCitationDto> presentCitations(User user, String storedJson) {
        return presentCitations(user, null, storedJson);
    }

    /** Chatbot-scoped saved citations, respecting department-manager vs regular-user role boundaries per bot. */
    public List<RagCitationDto> presentCitations(User user, ChatBot bot, String storedJson) {
        boolean canView = user != null && (user.hasRole("ROLE_ADMIN")
                || hasPermissionForChatBot(user, bot, Permission.CHAT_VIEW_CITATIONS));
        return presentCitationsWithResolvedPermission(user, storedJson, canView);
    }

    /**
     * Same as {@link #presentCitations(User, ChatBot, String)} using a pre-resolved {@code canViewCitations}
     * flag so rendering a long conversation does not repeat per-bot permission queries for every message.
     */
    public List<RagCitationDto> presentCitationsWithResolvedPermission(User user, String storedJson, boolean canViewCitations) {
        if (user == null || !canViewCitations || storedJson == null || storedJson.isBlank()) {
            return List.of();
        }
        List<RagCitationDto> stored = RagCitationDto.fromJson(storedJson);
        if (stored.isEmpty()) {
            return List.of();
        }
        if (chatAttachmentService != null) {
            stored = chatAttachmentService.availableCitations(user, stored, false);
        }
        if (user.hasRole("ROLE_ADMIN")) {
            return stored;
        }
        return stored.stream().map(c -> new RagCitationDto(c.source(), c.location(), c.snippet(), c.documentId()))
                .toList();
    }

    /** Enforce current privileges for every transport, including previously saved answers. */
    public static List<RagCitationDto> visibleCitations(User user, List<RagCitationDto> citations) {
        if (user == null || citations == null || citations.isEmpty()) return List.of();
        if (user.hasRole("ROLE_ADMIN")) return citations;
        if (!user.hasPermission(Permission.CHAT_VIEW_CITATIONS)) return List.of();
        return citations.stream().map(c -> new RagCitationDto(c.source(), c.location(), c.snippet(), c.documentId()))
                .toList();
    }

    /** Chatbot-scoped citation filter: hides RAG sources when a department manager uses another department's bot as a regular user. */
    public List<RagCitationDto> visibleCitations(User user, ChatBot bot, List<RagCitationDto> citations) {
        if (user == null || citations == null || citations.isEmpty()) return List.of();
        if (user.hasRole("ROLE_ADMIN")) return citations;
        if (!hasPermissionForChatBot(user, bot, Permission.CHAT_VIEW_CITATIONS)) return List.of();
        return citations.stream().map(c -> new RagCitationDto(c.source(), c.location(), c.snippet(), c.documentId()))
                .toList();
    }

    /** Chatbot-scoped deep-reasoning toggle check (also used by {@code ChatApiController} SSE streaming). */
    public boolean canToggleThinking(User user, ChatBot bot) {
        return user != null && (user.hasRole("ROLE_ADMIN")
                || hasPermissionForChatBot(user, bot, Permission.CHAT_THINKING_TOGGLE));
    }

    /** File text goes to the model. The saved bubble stays the user's question. */
    public static String modelMessage(String userMessage, String attachmentContext) {
        if (attachmentContext == null || attachmentContext.isBlank()) {
            return userMessage;
        }
        return attachmentContext.strip() + "\n\nUser question:\n" + userMessage;
    }

    /** Approximate token estimator (~3.2 characters/token across mixed Persian and English text). */
    public static int estimateTokens(String text) {
        if (text == null || text.isBlank()) {
            return 0;
        }
        return Math.max(1, (int) Math.ceil(text.length() / 3.2));
    }

    public static int estimatePromptTokens(List<ChatMessage> history,
                                           String userMessage,
                                           LlmService.RagRetrievalResult rag) {
        int chars = userMessage != null ? userMessage.length() : 0;
        if (history != null) {
            for (ChatMessage m : history) {
                if (m.getContent() != null) {
                    chars += m.getContent().length();
                }
            }
        }
        if (rag != null && rag.contextText() != null) {
            chars += rag.contextText().length();
        }
        // Reading a long document part by part also used the model.
        if (rag != null) chars += rag.readChars();
        return Math.max(1, (int) Math.ceil(chars / 3.2));
    }

    private String truncate(String text, int maxLen) {
        if (text == null) return "";
        return text.length() > maxLen ? text.substring(0, maxLen) + "..." : text;
    }
}
