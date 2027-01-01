package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.dto.RagCitationDto;
import com.hnp.privatechatbot.entity.ChatMessage;
import com.hnp.privatechatbot.entity.ChatSession;
import com.hnp.privatechatbot.entity.FeedbackReason;
import com.hnp.privatechatbot.entity.MessageFeedback;
import com.hnp.privatechatbot.entity.Permission;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.repository.ChatMessageRepository;
import com.hnp.privatechatbot.repository.MessageFeedbackRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Stores ratings of assistant replies and serves the administrator's review queue.
 * Rating needs {@link Permission#CHAT_FEEDBACK} and ownership of the conversation.
 * The admin route guards the review methods with {@link Permission#ADMIN_REVIEW_FEEDBACK}.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class FeedbackService {

    static final int MAX_TEXT = 1000;
    private static final int PAGE_SIZE = 20;

    private final MessageFeedbackRepository feedbackRepository;
    private final ChatMessageRepository messageRepository;
    private final ChatAttachmentService attachments;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ChatService chatService;

    /** One review card. Everything is resolved here because the view runs without a database session. */
    public record Item(Long id, Long sessionId, String username, String fullName, String chatbotName,
                       boolean helpful, String reason, String comment, String question, String answer,
                       List<RagCitationDto> sources, LocalDateTime updatedAt, boolean regenerated,
                       boolean reviewed, String reviewNote, String reviewedBy, LocalDateTime reviewedAt) {}

    /** One page of the queue with totals that ignore the active filter. */
    public record Queue(List<Item> items, long matched, int page, int totalPages,
                        long helpfulTotal, long unhelpfulTotal, long waiting) {}

    /** Creates or replaces the user's rating of one reply. A changed rating returns to the review queue. */
    @Transactional
    public void rate(User user, Long messageId, boolean helpful, FeedbackReason reason, String comment) {
        ChatMessage message = ownedReply(user, messageId);
        MessageFeedback row = feedbackRepository.findByMessageId(messageId).orElseGet(MessageFeedback::new);
        row.setMessageId(messageId);
        row.setSession(message.getSession());
        row.setHelpful(helpful);
        row.setReason(helpful ? null : reason == null ? FeedbackReason.OTHER : reason);
        row.setComment(clean(comment));
        row.setQuestion(questionBefore(message));
        row.setAnswer(message.getDisplayContent());
        row.setRagSources(message.getRagSources());
        row.setUpdatedAt(LocalDateTime.now());
        row.setReviewed(false);
        row.setReviewedBy(null);
        row.setReviewedAt(null);
        feedbackRepository.save(row);
        log.info("Reply rated: user={}, messageId={}, helpful={}, reason={}",
                user.getUsername(), messageId, helpful, row.getReason());
    }

    /** Removes the user's own rating. Removing a missing rating is not an error. */
    @Transactional
    public void withdraw(User user, Long messageId) {
        ownedReply(user, messageId);
        feedbackRepository.findByMessageId(messageId).ifPresent(feedbackRepository::delete);
    }

    /** Current rating by message id, used to restore the buttons when a conversation is opened. */
    @Transactional(readOnly = true)
    public Map<Long, Boolean> ratings(ChatSession session) {
        Map<Long, Boolean> ratings = new HashMap<>();
        for (MessageFeedback row : feedbackRepository.findBySessionIdAndMessageIdIsNotNull(session.getId())) {
            ratings.put(row.getMessageId(), row.isHelpful());
        }
        return ratings;
    }

    /**
     * Lists ratings for review.
     *
     * @param q        text to find in the question, answer, notes or user
     * @param helpful  only this rating, or null for both
     * @param reviewed only this state, or null for both
     */
    @Transactional(readOnly = true)
    public Queue queue(String q, Boolean helpful, Boolean reviewed, Long chatbotId, int page) {
        int current = Math.max(page, 0);
        Page<MessageFeedback> rows = feedbackRepository.searchQueue(q, helpful, reviewed, chatbotId,
                PageRequest.of(current, PAGE_SIZE));
        // Reviewing the last item of the last page would otherwise leave an empty page.
        if (rows.getTotalPages() > 0 && current >= rows.getTotalPages()) {
            current = rows.getTotalPages() - 1;
            rows = feedbackRepository.searchQueue(q, helpful, reviewed, chatbotId, PageRequest.of(current, PAGE_SIZE));
        }
        return new Queue(rows.getContent().stream().map(this::toItem).toList(),
                rows.getTotalElements(), current, rows.getTotalPages(),
                feedbackRepository.countByHelpfulAndSessionArchivedAtIsNull(true),
                feedbackRepository.countByHelpfulAndSessionArchivedAtIsNull(false),
                feedbackRepository.countByHelpfulAndReviewedAndSessionArchivedAtIsNull(false, false));
    }

    /** Marks an item as reviewed, or returns it to the queue. The note is kept in both cases. */
    @Transactional
    public void review(Long id, boolean reviewed, String note, String actor) {
        MessageFeedback row = feedbackRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("این بازخورد دیگر وجود ندارد"));
        row.setReviewed(reviewed);
        row.setReviewNote(clean(note));
        row.setReviewedBy(reviewed ? actor : null);
        row.setReviewedAt(reviewed ? LocalDateTime.now() : null);
        log.info("Feedback review saved: id={}, reviewed={}, actor={}", id, reviewed, actor);
    }

    private ChatMessage ownedReply(User user, Long messageId) {
        ChatMessage message = messageRepository.findOwnedByUser(messageId, user)
                .filter(m -> m.getRole() == ChatMessage.Role.ASSISTANT)
                .orElseThrow(() -> new IllegalArgumentException("پاسخ پیدا نشد"));
        var bot = message.getSession() != null ? message.getSession().getChatBot() : null;
        if (chatService != null && bot != null) {
            chatService.verifyAccess(user, bot);
            if (!chatService.hasPermissionForChatBot(user, bot, Permission.CHAT_FEEDBACK)) {
                throw new SecurityException("گروه شما اجازهٔ ثبت بازخورد ندارد");
            }
        } else if (!user.hasPermission(Permission.CHAT_FEEDBACK)) {
            throw new SecurityException("گروه شما اجازهٔ ثبت بازخورد ندارد");
        }
        return message;
    }

    /** The last user turn before the reply. */
    private String questionBefore(ChatMessage reply) {
        String question = "";
        for (ChatMessage message : messageRepository.findBySessionOrderByCreatedAtAsc(reply.getSession())) {
            if (message.getId().equals(reply.getId())) {
                break;
            }
            if (message.getRole() == ChatMessage.Role.USER) {
                question = message.getContent();
            }
        }
        return question;
    }

    private Item toItem(MessageFeedback row) {
        ChatSession session = row.getSession();
        User owner = session.getUser();
        // Passages of a deleted private file stay hidden, as in the audit view.
        List<RagCitationDto> sources = attachments.availableCitations(
                null, RagCitationDto.fromJson(row.getRagSources()), true);
        return new Item(row.getId(), session.getId(), owner.getUsername(), owner.getFullName(),
                session.getChatBot().getName(), row.isHelpful(),
                row.getReason() == null ? null : row.getReason().getTitleFa(), row.getComment(),
                row.getQuestion(), row.getAnswer(), sources, row.getUpdatedAt(), row.getMessageId() == null,
                row.isReviewed(), row.getReviewNote(), row.getReviewedBy(), row.getReviewedAt());
    }

    /** Browsers submit form line breaks as CRLF, which would count twice against the column length. */
    private static String clean(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        String value = text.replace("\r\n", "\n").trim();
        return value.length() > MAX_TEXT ? value.substring(0, MAX_TEXT) : value;
    }
}
