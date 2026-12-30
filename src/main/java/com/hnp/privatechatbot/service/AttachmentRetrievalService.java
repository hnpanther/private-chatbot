package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.entity.AttachmentState;
import com.hnp.privatechatbot.entity.ChatAttachment;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.repository.ChatAttachmentRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionOperations;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads a private file through its own corpus. Organizational chunks are never a fallback,
 * and a passage is loaded only after the file has been limited to this owner and conversation.
 */
@Service
@Slf4j
public class AttachmentRetrievalService {

    private static final List<AttachmentState> READABLE = List.of(AttachmentState.READY);

    private final ChatAttachmentRepository attachments;
    private final AttachmentCorpus corpus;
    private final AttachmentVectorSearch vectors;
    private final TransactionOperations transactions;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ChatAttachmentPolicyService attachmentPolicyService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.hnp.privatechatbot.repository.ChatBotRepository chatBotRepository;

    @Value("${app.rag.top-k:5}")
    private int topK = 5;

    @Value("${app.rag.similarity-threshold:0.60}")
    private double similarityThreshold = 0.60;

    @Value("${app.chat.context-tokens:64000}")
    private int contextTokens = 64_000;

    @Value("${app.chat.attachment.prompt-chars:200000}")
    private int promptChars = 200_000;

    @Value("${app.chat.attachment.summary-batches:8}")
    private int summaryBatches = 8;

    public AttachmentRetrievalService(ChatAttachmentRepository attachments,
                                      AttachmentCorpus corpus,
                                      AttachmentVectorSearch vectors,
                                      TransactionOperations transactions) {
        this.attachments = attachments;
        this.corpus = corpus;
        this.vectors = vectors;
        this.transactions = transactions;
    }

    /**
     * Characters left for private passages after the question, history and organizational evidence.
     * {@code modelTokens} is the window of the selected chatbot. Zero keeps the configured default.
     */
    public int room(String question, List<com.hnp.privatechatbot.entity.ChatMessage> history, String ragText,
                    int modelTokens) {
        int occupied = question == null ? 0 : question.length();
        if (history != null) {
            for (var message : history) {
                if (message.getContent() != null) {
                    occupied += message.getContent().length();
                }
            }
        }
        if (ragText != null) {
            occupied += ragText.length();
        }
        int window = modelTokens > 0 ? modelTokens : contextTokens;
        return PromptBudget.room(window, occupied, promptChars);
    }

    /**
     * Passages for this turn. {@code mode} decides whether other files in the same conversation
     * may be added after the files the user selected.
     */
    public AttachmentRanking.Selection retrieve(User user, Long sessionId, Long chatbotId,
                                                Collection<String> selectedIds, RetrievalMode mode,
                                                String question, String query, int room) {
        List<String> chosen = transactions.execute(status -> {
            List<String> ids = new ArrayList<>();
            for (ChatAttachment file : eligible(user, sessionId, chatbotId, selectedIds, mode)) {
                ids.add(file.getId());
            }
            return ids;
        });
        List<String> order = chosen == null ? List.of() : chosen;
        for (String id : order) {
            if (!corpus.indexed(id)) {
                corpus.reindex(id);
            }
        }
        List<String> stillReady = transactions.execute(status -> attachments.findByOwnerAndIdIn(user, order).stream()
                .filter(file -> file.getState() == AttachmentState.READY)
                .map(ChatAttachment::getId)
                .toList());
        List<String> liveOrder = stillReady == null ? List.of() : stillReady;
        List<AttachmentRanking.Passage> passages = corpus.load(user, liveOrder);
        Map<String, Double> semantic = Map.of();
        if (!AttachmentRanking.SUMMARY.matcher(question == null ? "" : question).find()) {
            try {
                semantic = vectors.search(user.getId(), liveOrder, query == null ? question : query, topK * Math.max(1, liveOrder.size()));
            } catch (RuntimeException ex) {
                log.warn("Private semantic search was skipped ({})", ex.getClass().getSimpleName());
            }
        }
        AttachmentRanking.Selection selection = AttachmentRanking.select(
                passages, liveOrder, question, query, semantic, topK, room, summaryBatches, similarityThreshold);
        if (liveOrder.size() < order.size() && selection.directAnswer() == null) {
            String coverage = selection.coverage() == null ? "" : selection.coverage() + " ";
            coverage = coverage + "یک پیوست در حین جستجو حذف شد.";
            return new AttachmentRanking.Selection(selection.evidence(), selection.citations(),
                    selection.directAnswer(), selection.batches(), coverage.strip());
        }
        return selection;
    }

    /**
     * Selected files stay ahead of other files in this conversation.
     * Attachments-only mode does not add those other files when the user already chose some.
     */
    private List<ChatAttachment> eligible(User user, Long sessionId, Long chatbotId,
                                          Collection<String> selectedIds, RetrievalMode mode) {
        boolean allowOcr = true;
        if (attachmentPolicyService != null && chatbotId != null && chatBotRepository != null) {
            var bot = chatBotRepository.findById(chatbotId).orElse(null);
            allowOcr = bot != null
                    ? attachmentPolicyService.resolveForChatBot(user, bot).canUseOcr()
                    : attachmentPolicyService.resolve(user).canUseOcr();
        }
        LinkedHashMap<String, ChatAttachment> files = new LinkedHashMap<>();
        List<String> requested = selectedIds == null ? List.of()
                : selectedIds.stream().filter(id -> id != null && !id.isBlank()).distinct().toList();
        if (!requested.isEmpty()) {
            List<ChatAttachment> rows = attachments.findByOwnerAndIdIn(user, requested);
            if (rows.size() != requested.size()) {
                throw new IllegalArgumentException("یک یا چند فایل پیدا نشد");
            }
            Map<String, ChatAttachment> byId = new LinkedHashMap<>();
            rows.forEach(row -> byId.put(row.getId(), row));
            for (String id : requested) {
                accept(files, byId.get(id), sessionId, chatbotId, allowOcr);
            }
        }
        boolean widen = mode != RetrievalMode.ATTACHMENTS_ONLY || requested.isEmpty();
        if (widen && sessionId != null) {
            for (ChatAttachment row : attachments.findReadyInSession(user, sessionId, READABLE)) {
                if (chatbotId == null || row.getChatBot() == null || chatbotId.equals(row.getChatBot().getId())) {
                    if (row.getState() == AttachmentState.READY
                            && (allowOcr || row.getFormat() == null || !row.getFormat().isImage())) {
                        files.putIfAbsent(row.getId(), row);
                    }
                }
            }
        }
        return List.copyOf(files.values());
    }

    private static void accept(Map<String, ChatAttachment> files, ChatAttachment row, Long sessionId, Long chatbotId,
                               boolean allowOcr) {
        if (row.getChatBot() == null || chatbotId == null || !chatbotId.equals(row.getChatBot().getId())) {
            throw new IllegalArgumentException("این فایل برای این چت‌بات نیست");
        }
        Long bound = row.getSession() == null ? null : row.getSession().getId();
        if (bound != null && (sessionId == null || !bound.equals(sessionId))) {
            throw new IllegalArgumentException("این فایل به گفتگوی دیگری وصل شده است");
        }
        // Exclude image-derived OCR passages when bot-scoped OCR usage is denied for this user (A11).
        if (!allowOcr && row.getFormat() != null && row.getFormat().isImage()) {
            return;
        }
        if (row.getState() == AttachmentState.READY) {
            files.put(row.getId(), row);
        }
    }
}
