package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.dto.PageView;
import com.hnp.privatechatbot.entity.*;
import com.hnp.privatechatbot.repository.ChatBotRepository;
import com.hnp.privatechatbot.repository.ChatbotAccessRepository;
import com.hnp.privatechatbot.repository.ChatbotAccessRepository.Category;
import com.hnp.privatechatbot.repository.ChatbotAccessRepository.Member;
import com.hnp.privatechatbot.repository.DepartmentRepository;
import com.hnp.privatechatbot.repository.UserRepository;
import com.hnp.privatechatbot.util.TextSearch;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageImpl;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;
import java.util.stream.Collectors;

/**
 * Access to chatbots beyond the owning department: further departments, managers of one chatbot, and single members
 * with an optional limit to some document categories.
 *
 * <p>A manager reviews requests, members and documents of the own chatbots. Settings and conversations stay closed.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ChatbotAccessService {

    private static final int MAX_CATEGORY_NAME = 100;

    private final ChatbotAccessRepository access;
    private final ChatBotRepository chatBots;
    private final UserRepository users;
    private final DepartmentRepository departments;

    // ── Who may use or manage a chatbot ───────────────────────────────────────

    /** Active chatbots open to this person through a further department or an own membership. */
    @Transactional(readOnly = true)
    public List<ChatBot> usableChatBots(User user, Collection<Department> effectiveDepartments) {
        Set<Long> ids = new LinkedHashSet<>(access.chatbotsOfDepartments(
                effectiveDepartments.stream().map(Department::getId).filter(Objects::nonNull).toList()));
        if (user.getId() != null) ids.addAll(access.memberChatbots(user.getId()));
        return ids.isEmpty() ? List.of() : chatBots.findAllById(ids).stream().filter(ChatBot::isActive)
                .sorted(Comparator.comparing(ChatBot::getName)).toList();
    }

    @Transactional(readOnly = true)
    public List<ChatBot> managedChatBots(User user) {
        if (user == null || user.getId() == null) return List.of();
        Set<Long> ids = access.managedChatbots(user.getId());
        return ids.isEmpty() ? List.of() : chatBots.findAllById(ids).stream().sorted(Comparator.comparing(ChatBot::getName)).toList();
    }

    /** Chatbots whose requests and members this person reviews: all for the full administrator. */
    @Transactional(readOnly = true)
    public List<ChatBot> reviewableChatBots(User actor) {
        return actor.hasRole("ROLE_ADMIN")
                ? chatBots.findAll().stream().sorted(Comparator.comparing(ChatBot::getName)).toList() : managedChatBots(actor);
    }

    /** Throws {@link SecurityException} for a chatbot outside {@link #reviewableChatBots}. */
    public void requireReviewer(User actor, long chatbotId) {
        if (!actor.hasRole("ROLE_ADMIN") && !access.managedChatbots(actor.getId()).contains(chatbotId)) {
            throw new SecurityException("شما مدیر این چت‌بات نیستید.");
        }
    }

    /**
     * Documents this person may read in this chatbot, or null without a limit. A limit applies even when the person
     * also has access through a department. Administrators and managers of the chatbot are never limited.
     */
    public Set<Long> allowedDocuments(User user, ChatBot bot) {
        if (user.getId() == null || bot.getId() == null || user.hasRole("ROLE_ADMIN")
                || user.hasPermission(Permission.ADMIN_ALL_DEPARTMENTS)) return null;
        Set<Long> allowed = access.allowedDocuments(bot.getId(), user.getId());
        return allowed == null || access.managedChatbots(user.getId()).contains(bot.getId()) ? null : allowed;
    }

    // ── Settings of a chatbot (full administrator) ────────────────────────────

    public Map<Long, List<Long>> departmentsByChatbot() {
        return access.departmentsByChatbot();
    }

    public Map<Long, List<String>> managersByChatbot() {
        return access.managersByChatbot();
    }

    /** @param managerNames usernames or mobile numbers */
    @Transactional
    public void saveSettings(ChatBot bot, Collection<Long> departmentIds, Collection<String> managerNames) {
        Set<Long> further = new LinkedHashSet<>(departmentIds);
        further.remove(bot.getDepartment().getId());
        if (departments.findAllById(further).size() != further.size()) {
            throw new IllegalArgumentException("واحد سازمانی انتخاب‌شده پیدا نشد.");
        }
        Set<Long> managers = new LinkedHashSet<>();
        managerNames.stream().map(String::strip).filter(name -> !name.isEmpty()).forEach(name -> managers.add(account(name).getId()));
        access.replaceDepartments(bot.getId(), further);
        access.replaceManagers(bot.getId(), managers);
        log.info("Chatbot access saved: chatbotId={}, furtherDepartments={}, managers={}", bot.getId(), further, managers);
    }

    /** The links belong to the settings of the chatbot, so they are removed with it. Members block the deletion earlier. */
    @Transactional
    public void deleteSettings(long chatbotId) {
        access.replaceDepartments(chatbotId, List.of());
        access.replaceManagers(chatbotId, List.of());
    }

    // ── Members ───────────────────────────────────────────────────────────────

    /** One page of members of the chatbots in {@code scope}. */
    @Transactional(readOnly = true)
    public PageView<Member> members(Collection<ChatBot> scope, String q, int page) {
        List<Long> ids = scope.stream().map(ChatBot::getId).toList();
        return PageView.load(q, page, p -> new PageImpl<>(access.members(ids, q, p.getPageSize(), p.getOffset()), p,
                access.countMembers(ids, q)));
    }

    public Map<Long, List<Long>> categoriesByMember(Collection<Member> members) {
        return access.categoriesByMember(members.stream().map(Member::id).toList());
    }

    /** Gives an existing account access, or changes its limit. */
    @Transactional
    public void grant(User actor, long chatbotId, User person, boolean allDocuments, Collection<Long> categoryIds) {
        requireReviewer(actor, chatbotId);
        requireLimit(allDocuments, categoryIds);
        access.saveMember(chatbotId, person.getId(), allDocuments, categoryIds, actor.getUsername());
        log.info("Chatbot access granted: chatbotId={}, userId={}, allDocuments={}, categories={}, actor={}",
                chatbotId, person.getId(), allDocuments, categoryIds, actor.getUsername());
    }

    /** Finds the person by username or mobile number. */
    @Transactional
    public void grantByName(User actor, long chatbotId, String account, boolean allDocuments, Collection<Long> categoryIds) {
        requireReviewer(actor, chatbotId);
        grant(actor, chatbotId, account(account == null ? "" : account.strip()), allDocuments, categoryIds);
    }

    /** The whole text must match, so a manager cannot search through the accounts of the organization. */
    private User account(String text) {
        return users.findByUsernameIgnoreCase(text).or(() -> byMobile(text))
                .orElseThrow(() -> new IllegalArgumentException("حسابی با نام کاربری یا شماره همراه «" + text + "» پیدا نشد."));
    }

    private Optional<User> byMobile(String text) {
        try {
            String mobile = com.hnp.privatechatbot.util.OtpCryptoUtil.normalizeMobile(text);
            return mobile == null ? Optional.empty() : users.findByMobile(mobile).stream().findFirst();
        } catch (IllegalArgumentException notAMobile) {
            return Optional.empty();
        }
    }

    @Transactional
    public void changeLimit(User actor, long memberId, boolean allDocuments, Collection<Long> categoryIds) {
        Member member = member(memberId);
        requireReviewer(actor, member.chatbotId());
        requireLimit(allDocuments, categoryIds);
        access.saveMember(member.chatbotId(), member.userId(), allDocuments, categoryIds, actor.getUsername());
        log.info("Chatbot access changed: memberId={}, allDocuments={}, categories={}, actor={}", memberId, allDocuments,
                categoryIds, actor.getUsername());
    }

    /** Ends the own access. Access through a department stays. */
    @Transactional
    public void remove(User actor, long memberId) {
        Member member = member(memberId);
        requireReviewer(actor, member.chatbotId());
        access.deleteMember(memberId);
        log.info("Chatbot access removed: chatbotId={}, userId={}, actor={}", member.chatbotId(), member.userId(), actor.getUsername());
    }

    private Member member(long id) {
        return access.member(id).orElseThrow(() -> new IllegalArgumentException("این دسترسی دیگر وجود ندارد."));
    }

    void requireLimit(boolean allDocuments, Collection<Long> categoryIds) {
        if (!allDocuments && categoryIds.isEmpty()) {
            throw new IllegalArgumentException("برای دسترسی محدود، حداقل یک دستهٔ سند را انتخاب کنید.");
        }
        requireCategories(categoryIds);
    }

    // ── Categories ────────────────────────────────────────────────────────────

    public List<Category> categories() {
        return access.categories();
    }

    /** Category ids of the listed documents. */
    public Map<Long, List<Long>> categoriesByDocument(Collection<KnowledgeDocument> documents) {
        return access.categoriesByDocument(documents.stream().map(KnowledgeDocument::getId).toList());
    }

    void saveDocumentCategories(long documentId, Collection<Long> categoryIds) {
        access.replaceDocumentCategories(documentId, categoryIds);
    }

    public void requireCategories(Collection<Long> ids) {
        if (!access.categories().stream().map(Category::id).collect(Collectors.toSet()).containsAll(ids)) {
            throw new IllegalArgumentException("یکی از دسته‌های انتخاب‌شده دیگر وجود ندارد.");
        }
    }

    /** Creates a category without an id, and renames the existing one otherwise. */
    @Transactional
    public void saveCategory(Long id, String name) {
        String title = name == null ? "" : name.strip().replaceAll("\\s+", " ");
        if (title.length() > MAX_CATEGORY_NAME || TextSearch.compact(title).length() < 2) {
            throw new IllegalArgumentException("نام دسته باید بین ۲ تا ۱۰۰ نویسه باشد.");
        }
        if (access.categoryNameTaken(title, id)) {
            throw new IllegalArgumentException("دستهٔ دیگری با همین نام وجود دارد.");
        }
        if (id == null) {
            access.createCategory(title);
        } else if (!access.renameCategory(id, title)) {
            throw new IllegalArgumentException("این دسته پیدا نشد.");
        }
        log.info("Document category saved: id={}", id);
    }

    @Transactional
    public void deleteCategory(long id) {
        Category category = access.categories().stream().filter(c -> c.id() == id).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("این دسته پیدا نشد."));
        if (category.documents() + category.members() > 0) {
            throw new IllegalStateException("«" + category.name() + "» استفاده شده و قابل حذف نیست. اطلاعات مرتبط: "
                    + category.documents() + " سند، " + category.members() + " دسترسی کاربر.");
        }
        access.deleteCategory(id);
        log.info("Document category deleted: id={}", id);
    }
}
