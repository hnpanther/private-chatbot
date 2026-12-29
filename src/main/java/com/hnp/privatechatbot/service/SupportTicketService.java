package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.dto.PageView;
import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.entity.Permission;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.repository.SupportTicketRepository;
import com.hnp.privatechatbot.repository.SupportTicketRepository.TicketMessageRow;
import com.hnp.privatechatbot.repository.SupportTicketRepository.TicketSummary;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageImpl;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * Business logic and authorization for user support tickets reviewed by system administrators,
 * department managers, and chatbot managers.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class SupportTicketService {

    public static final Set<String> CATEGORIES = Set.of("GENERAL", "ACCESS", "DOCUMENT", "BUG", "OTHER");
    public static final Set<String> PRIORITIES = Set.of("LOW", "NORMAL", "HIGH");
    public static final Set<String> STATUSES   = Set.of("OPEN", "IN_PROGRESS", "ANSWERED", "CLOSED");

    private static final DateTimeFormatter NUMBER_DATE = DateTimeFormatter.ofPattern("yyMMdd");
    private static final SecureRandom RANDOM = new SecureRandom();

    private final SupportTicketRepository tickets;
    private final ChatService chatService;
    private final ChatbotAccessService accessService;

    /** Full ticket thread view combining summary metadata and ordered messages. */
    public record TicketThread(TicketSummary summary, List<TicketMessageRow> messages) {}

    // ── End-User Ticketing ────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public PageView<TicketSummary> listUserTickets(User user, String status, String q, int page) {
        requireCanUseTickets(user);
        return PageView.load(q, page, p -> new PageImpl<>(
                tickets.listForUser(user.getId(), status, q, p.getPageSize(), p.getOffset()),
                p,
                tickets.countForUser(user.getId(), status, q)));
    }

    @Transactional
    public long createTicket(User user, Long chatbotId, String subject, String category, String priority, String body) {
        requireCanUseTickets(user);
        String cleanSubject = validateSubject(subject);
        String cleanBody = validateBody(body);
        String cleanCategory = normalizeChoice(category, CATEGORIES, "GENERAL");
        String cleanPriority = normalizeChoice(priority, PRIORITIES, "NORMAL");

        if (chatbotId != null) {
            boolean accessible = chatService.getAccessibleChatBots(user).stream()
                    .anyMatch(b -> b.getId().equals(chatbotId));
            if (!accessible) {
                throw new SecurityException("شما به چت‌بات انتخاب‌شده دسترسی ندارید.");
            }
        }

        LocalDateTime now = LocalDateTime.now();
        String number = ticketNumber(now);
        long id = tickets.createTicket(number, user.getId(), chatbotId, cleanSubject, cleanCategory, cleanPriority, now);
        tickets.addMessage(id, user.getId(), false, cleanBody, now);
        log.info("Support ticket created: id={}, number={}, user={}, chatbotId={}", id, number, user.getUsername(), chatbotId);
        return id;
    }

    @Transactional(readOnly = true)
    public TicketThread getUserTicket(User user, long ticketId) {
        requireCanUseTickets(user);
        TicketSummary summary = loadTicket(ticketId);
        if (summary.userId() != user.getId()) {
            throw new SecurityException("دسترسی به تیکت کاربر دیگر مجاز نیست.");
        }
        return new TicketThread(summary, tickets.messages(ticketId));
    }

    @Transactional
    public void replyByUser(User user, long ticketId, String body) {
        requireCanUseTickets(user);
        TicketSummary summary = loadTicket(ticketId);
        if (summary.userId() != user.getId()) {
            throw new SecurityException("دسترسی به تیکت کاربر دیگر مجاز نیست.");
        }
        if ("CLOSED".equals(summary.status())) {
            throw new IllegalStateException("این تیکت بسته شده است. برای موضوع جدید تیکت تازه ثبت کنید.");
        }
        String cleanBody = validateBody(body);
        LocalDateTime now = LocalDateTime.now();
        tickets.addMessage(ticketId, user.getId(), false, cleanBody, now);
        if ("ANSWERED".equals(summary.status())) {
            tickets.updateStatus(ticketId, "OPEN", now);
        }
        log.info("User replied to ticket: id={}, user={}", ticketId, user.getUsername());
    }

    @Transactional
    public void closeByUser(User user, long ticketId) {
        requireCanUseTickets(user);
        TicketSummary summary = loadTicket(ticketId);
        if (summary.userId() != user.getId()) {
            throw new SecurityException("دسترسی به تیکت کاربر دیگر مجاز نیست.");
        }
        tickets.updateStatus(ticketId, "CLOSED", LocalDateTime.now());
        log.info("Ticket closed by user: id={}, user={}", ticketId, user.getUsername());
    }

    // ── Admin & Chatbot/Department Manager Ticketing ──────────────────────────

    public boolean isGlobalTicketManager(User actor) {
        return actor != null && (actor.hasRole("ROLE_ADMIN") || actor.hasPermission(Permission.ADMIN_MANAGE_TICKETS));
    }

    @Transactional(readOnly = true)
    public List<ChatBot> manageableChatBots(User actor) {
        return accessService.ticketChatBots(actor);
    }

    @Transactional(readOnly = true)
    public PageView<TicketSummary> listAdminTickets(User actor, String status, Long chatbotId, String q, int page) {
        Collection<Long> scope = adminChatbotScope(actor);
        if (scope != null && chatbotId != null && !scope.contains(chatbotId)) {
            throw new SecurityException("شما مجوز مشاهدهٔ تیکت‌های این چت‌بات را ندارید.");
        }
        return PageView.load(q, page, p -> new PageImpl<>(
                tickets.listForAdmin(scope, status, chatbotId, q, p.getPageSize(), p.getOffset()),
                p,
                tickets.countForAdmin(scope, status, chatbotId, q)));
    }

    @Transactional(readOnly = true)
    public long countOpenForAdmin(User actor) {
        return tickets.countOpen(adminChatbotScope(actor));
    }

    @Transactional(readOnly = true)
    public TicketThread getAdminTicket(User actor, long ticketId) {
        TicketSummary summary = loadTicket(ticketId);
        requireAdminTicketAccess(actor, summary);
        return new TicketThread(summary, tickets.messages(ticketId));
    }

    @Transactional
    public void replyByStaff(User actor, long ticketId, String body, String nextStatus) {
        TicketSummary summary = loadTicket(ticketId);
        requireAdminTicketAccess(actor, summary);
        String cleanBody = validateBody(body);
        String targetStatus = (nextStatus != null && STATUSES.contains(nextStatus.toUpperCase(Locale.ROOT)))
                ? nextStatus.toUpperCase(Locale.ROOT)
                : "ANSWERED";
        LocalDateTime now = LocalDateTime.now();
        tickets.addMessage(ticketId, actor.getId(), true, cleanBody, now);
        tickets.updateStatus(ticketId, targetStatus, now);
        log.info("Staff replied to ticket: id={}, staff={}, status={}", ticketId, actor.getUsername(), targetStatus);
    }

    @Transactional
    public void changeStatusByStaff(User actor, long ticketId, String status) {
        TicketSummary summary = loadTicket(ticketId);
        requireAdminTicketAccess(actor, summary);
        String cleanStatus = status == null ? "" : status.trim().toUpperCase(Locale.ROOT);
        if (!STATUSES.contains(cleanStatus)) {
            throw new IllegalArgumentException("وضعیت انتخاب‌شده معتبر نیست.");
        }
        tickets.updateStatus(ticketId, cleanStatus, LocalDateTime.now());
        log.info("Ticket status changed: id={}, status={}, staff={}", ticketId, cleanStatus, actor.getUsername());
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private Collection<Long> adminChatbotScope(User actor) {
        if (isGlobalTicketManager(actor)) {
            return null;
        }
        return accessService.ticketChatBots(actor).stream().map(ChatBot::getId).toList();
    }

    private void requireAdminTicketAccess(User actor, TicketSummary summary) {
        if (isGlobalTicketManager(actor)) {
            return;
        }
        if (summary.chatbotId() == null) {
            throw new SecurityException("تیکت‌های عمومی سامانه فقط توسط مدیر کل قابل بررسی است.");
        }
        if (accessService.ticketChatBots(actor).stream().noneMatch(bot -> bot.getId().equals(summary.chatbotId()))) {
            throw new SecurityException("شما مجوز بررسی تیکت‌های این چت‌بات را ندارید.");
        }
    }

    private static void requireCanUseTickets(User user) {
        if (user == null || (!user.hasRole("ROLE_ADMIN") && !user.hasPermission(Permission.TICKET_USE))) {
            throw new SecurityException("گروه دسترسی شما مجوز ثبت تیکت پشتیبانی را ندارد.");
        }
    }

    /** Four random digits repeat within a day, so a used number is drawn again and becomes longer when needed. */
    private String ticketNumber(LocalDateTime now) {
        String day = "TK-" + now.format(NUMBER_DATE) + "-";
        for (int attempt = 0; attempt < 5; attempt++) {
            String number = day + String.format(Locale.ROOT, "%04d", RANDOM.nextInt(10_000));
            if (!tickets.numberExists(number)) return number;
        }
        return day + String.format(Locale.ROOT, "%09d", RANDOM.nextInt(1_000_000_000));
    }

    private TicketSummary loadTicket(long ticketId) {
        return tickets.findById(ticketId)
                .orElseThrow(() -> new IllegalArgumentException("تیکت موردنظر پیدا نشد."));
    }

    private static String validateSubject(String subject) {
        String clean = subject == null ? "" : subject.strip().replaceAll("\\s+", " ");
        if (clean.length() < 3 || clean.length() > 200) {
            throw new IllegalArgumentException("موضوع تیکت باید بین ۳ تا ۲۰۰ نویسه باشد.");
        }
        return clean;
    }

    private static String validateBody(String body) {
        String clean = body == null ? "" : body.strip();
        if (clean.length() < 5 || clean.length() > 4000) {
            throw new IllegalArgumentException("متن پیام باید بین ۵ تا ۴۰۰۰ نویسه باشد.");
        }
        return clean;
    }

    private static String normalizeChoice(String value, Set<String> allowed, String fallback) {
        if (value == null || value.isBlank()) return fallback;
        String upper = value.trim().toUpperCase(Locale.ROOT);
        return allowed.contains(upper) ? upper : fallback;
    }
}
