package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.dto.DocumentLimit;
import com.hnp.privatechatbot.dto.PageView;
import com.hnp.privatechatbot.entity.*;
import com.hnp.privatechatbot.repository.ChatBotRepository;
import com.hnp.privatechatbot.repository.ChatbotAccessRepository;
import com.hnp.privatechatbot.repository.ChatbotAccessRepository.Category;
import com.hnp.privatechatbot.repository.ChatbotAccessRepository.DepartmentAccess;
import com.hnp.privatechatbot.repository.ChatbotAccessRepository.DocumentItem;
import com.hnp.privatechatbot.repository.ChatbotAccessRepository.Member;
import com.hnp.privatechatbot.repository.ChatbotAccessRepository.Person;
import com.hnp.privatechatbot.repository.ChatbotAccessRepository.RoleLimit;
import com.hnp.privatechatbot.repository.ChatbotAccessRepository.ScopedCategory;
import com.hnp.privatechatbot.repository.DepartmentRepository;
import com.hnp.privatechatbot.repository.RoleRepository;
import com.hnp.privatechatbot.repository.UserRepository;
import com.hnp.privatechatbot.util.DepartmentHierarchyUtil;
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
 * with an optional limit to some document categories and single documents.
 *
 * <p>A manager reviews requests, members and documents of the own chatbots. Settings and conversations stay closed.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ChatbotAccessService {

    private static final int MAX_CATEGORY_NAME = 100;
    /** Suggestions of one search in the access dialog. */
    private static final int SUGGESTIONS = 20;
    /** A longer list is a category. */
    private static final int MAX_SINGLE_DOCUMENTS = 200;

    private final ChatbotAccessRepository access;
    private final ChatBotRepository chatBots;
    private final UserRepository users;
    private final DepartmentRepository departments;
    private final RoleRepository roleRepository;

    @org.springframework.context.annotation.Lazy
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ChatbotDelegationService delegationService;

    /** Chatbot-scoped categories and documents returned to the access picker UI. */
    public record ScopeOptions(List<ScopedCategory> categories, List<DocumentItem> documents) {}

    // ── Who may use or manage a chatbot ───────────────────────────────────────

    /** Active chatbots open to this person through a further department, a granted role group, or an enabled direct membership. */
    @Transactional(readOnly = true)
    public List<ChatBot> usableChatBots(User user, Collection<Department> effectiveDepartments) {
        Set<Long> ids = new LinkedHashSet<>(access.chatbotsOfDepartments(
                effectiveDepartments.stream().map(Department::getId).filter(Objects::nonNull).toList()));
        if (user.getRoles() != null && !user.getRoles().isEmpty()) {
            Set<Long> roleIds = user.getRoles().stream().map(Role::getId).filter(Objects::nonNull).collect(Collectors.toSet());
            ids.addAll(access.chatbotsOfRoles(roleIds));
        }
        if (user.getId() != null) {
            ids.addAll(access.memberChatbots(user.getId()));
            ids.removeAll(access.disabledMemberChatbots(user.getId()));
        }
        return ids.isEmpty() ? List.of() : chatBots.findAllById(ids).stream().filter(ChatBot::isActive)
                .sorted(Comparator.comparing(ChatBot::getName)).toList();
    }

    /** Chatbots where {@code userId} was explicitly disabled by a manager (overrides department membership). */
    @Transactional(readOnly = true)
    public Set<Long> disabledChatbots(Long userId) {
        if (userId == null) return Set.of();
        return access.disabledMemberChatbots(userId);
    }

    /** Chatbots linked via {@code chatbot_departments} to any department in {@code effectiveDepartments}. */
    @Transactional(readOnly = true)
    public List<ChatBot> chatBotsOfFurtherDepartments(Collection<Department> effectiveDepartments) {
        Set<Long> ids = access.chatbotsOfDepartments(
                effectiveDepartments.stream().map(Department::getId).filter(Objects::nonNull).toList());
        return ids.isEmpty() ? List.of() : chatBots.findAllById(ids).stream()
                .sorted(Comparator.comparing(ChatBot::getName)).toList();
    }

    /**
     * Chatbots where this person is named as a manager. {@link ChatbotDelegationService} turns each of them into the
     * right to manage documents, so chatbots from a department permission must never be added here.
     */
    @Transactional(readOnly = true)
    public List<ChatBot> managedChatBots(User user) {
        return managedChatBots(user, null);
    }

    /** The own chatbots, and those of the department tree when the person holds {@code departmentPermission}. */
    private List<ChatBot> managedChatBots(User user, Permission departmentPermission) {
        if (user == null || user.getId() == null) return List.of();
        Set<Long> ids = new LinkedHashSet<>(access.managedChatbots(user.getId()));
        if (departmentPermission != null && (user.hasRole("ROLE_DEPT_ADMIN") || user.hasPermission(departmentPermission))) {
            ids.addAll(departmentManagedChatbotIds(user));
        }
        return ids.isEmpty() ? List.of() : chatBots.findAllById(ids).stream()
                .sorted(Comparator.comparing(ChatBot::getName)).toList();
    }

    /** True when {@code user} is a department manager whose hierarchy owns {@code bot}. */
    @Transactional(readOnly = true)
    public boolean isDepartmentManagerOf(User user, ChatBot bot) {
        if (user == null || bot == null || bot.getId() == null) return false;
        boolean deptMgrRole = user.hasRole("ROLE_DEPT_ADMIN")
                || user.hasPermission(Permission.DEPT_MANAGE_CHATBOTS)
                || user.hasPermission(Permission.DEPT_MANAGE_DOCUMENTS)
                || user.hasPermission(Permission.DEPT_MANAGE_ACCESS);
        if (!deptMgrRole || user.getDepartments() == null || user.getDepartments().isEmpty()) {
            return false;
        }
        if (bot.getDepartment() != null && bot.getDepartment().getId() != null) {
            Long ownerDeptId = bot.getDepartment().getId();
            if (user.getDepartments().stream().anyMatch(d -> d != null && ownerDeptId.equals(d.getId()))) {
                return true;
            }
        }
        return departmentManagedChatbotIds(user).contains(bot.getId());
    }

    /**
     * Returns true when {@code role} is {@code ROLE_DEPT_ADMIN} or a custom department-manager group
     * (carries {@code DEPT_MANAGE_*} capabilities without global {@code ROLE_ADMIN} / {@code ADMIN_ALL_DEPARTMENTS}).
     */
    public static boolean isDepartmentManagerRole(Role role) {
        if (role == null) return false;
        if ("ROLE_ADMIN".equals(role.getName())) return false;
        Set<Permission> perms = role.getEffectivePermissions();
        if (perms.contains(Permission.ADMIN_ALL_DEPARTMENTS)) return false;
        if ("ROLE_DEPT_ADMIN".equals(role.getName())) return true;
        return perms.contains(Permission.DEPT_MANAGE_CHATBOTS)
                || perms.contains(Permission.DEPT_MANAGE_DOCUMENTS)
                || perms.contains(Permission.DEPT_MANAGE_ACCESS)
                || perms.contains(Permission.DEPT_MANAGE_TICKETS);
    }

    /**
     * Returns true when {@code user} acts in a managerial/admin capacity for {@code bot}:
     * full system admin, department manager of {@code bot}'s owning department hierarchy,
     * explicit {@code chatbot_managers}, or a per-chatbot {@code ChatbotRoleGrant}.
     * Returns {@code false} when a department manager of unit A uses unit B's chatbot as a regular user.
     */
    @Transactional(readOnly = true)
    public boolean isManagerOf(User user, ChatBot bot) {
        if (user == null || bot == null) return false;
        if (user.hasRole("ROLE_ADMIN") || user.hasPermission(Permission.ADMIN_ALL_DEPARTMENTS)) {
            return true;
        }
        if (isDepartmentManagerOf(user, bot)) {
            return true;
        }
        if (user.getId() != null && bot.getId() != null) {
            if (access.managedChatbots(user.getId()).contains(bot.getId())) {
                return true;
            }
            if (delegationService != null && delegationService.allDelegatedChatbots(user).stream()
                    .anyMatch(b -> bot.getId().equals(b.getId()))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Resolves effective {@link Permission}s for {@code user} in the context of a specific {@code bot}.
     *
     * <p>When a department manager of one department chats with a chatbot they do NOT manage
     * (for instance, accessing another department's chatbot as a regular user), their department-manager
     * role contributes only {@link FixedRole#ROLE_USER} chat permissions on that chatbot so elevated
     * manager capabilities (RAG citations, deep reasoning toggle, private attachments, advanced tools)
     * never leak outside their managed chatbots. Any separate non-department-manager custom group keeps its rights.
     */
    @Transactional(readOnly = true)
    public Set<Permission> effectivePermissionsForChatBot(User user, ChatBot bot) {
        if (user == null) return EnumSet.noneOf(Permission.class);
        if (bot == null || isManagerOf(user, bot)) {
            Set<Permission> all = EnumSet.noneOf(Permission.class);
            if (user.getRoles() != null) {
                for (Role role : user.getRoles()) {
                    if (role != null) all.addAll(role.getEffectivePermissions());
                }
            }
            return all;
        }
        Set<Permission> scoped = EnumSet.noneOf(Permission.class);
        Set<Permission> regularBaseline = FixedRole.ROLE_USER.getPermissions();
        if (user.getRoles() != null) {
            for (Role role : user.getRoles()) {
                if (role == null) continue;
                Set<Permission> rolePerms = role.getEffectivePermissions();
                if (isDepartmentManagerRole(role)) {
                    for (Permission p : rolePerms) {
                        if (regularBaseline.contains(p)) {
                            scoped.add(p);
                        }
                    }
                } else {
                    scoped.addAll(rolePerms);
                }
            }
        }
        return scoped;
    }

    /** Chatbot-scoped permission check: department-manager chat rights apply only on chatbots the user manages. */
    @Transactional(readOnly = true)
    public boolean hasPermissionForChatBot(User user, ChatBot bot, Permission permission) {
        if (user == null || permission == null) return false;
        return effectivePermissionsForChatBot(user, bot).contains(permission);
    }

    private Set<Long> departmentManagedChatbotIds(User user) {
        if (user.getDepartments() == null || user.getDepartments().isEmpty()) return Set.of();
        Set<Department> expanded = DepartmentHierarchyUtil.expandWithDescendants(
                user.getDepartments(), departments.findAll(), true);
        Set<Long> deptIds = expanded.stream().map(Department::getId).filter(Objects::nonNull).collect(Collectors.toSet());
        if (deptIds.isEmpty()) return Set.of();
        Set<Long> botIds = new LinkedHashSet<>();
        for (ChatBot b : chatBots.findAll()) {
            if (b.getDepartment() != null && deptIds.contains(b.getDepartment().getId())) {
                botIds.add(b.getId());
            }
        }
        return botIds;
    }

    /** Chatbots whose requests and members this person may review: all for full admins. */
    @Transactional(readOnly = true)
    public List<ChatBot> reviewableChatBots(User actor) {
        if (actor.hasRole("ROLE_ADMIN") || actor.hasPermission(Permission.ADMIN_MANAGE_ACCESS)
                || actor.hasPermission(Permission.ADMIN_ALL_DEPARTMENTS)) {
            return chatBots.findAll().stream().sorted(Comparator.comparing(ChatBot::getName)).toList();
        }
        return managedChatBots(actor, Permission.DEPT_MANAGE_ACCESS);
    }

    /** Chatbots whose support tickets this person may answer. The right to manage access does not include them. */
    @Transactional(readOnly = true)
    public List<ChatBot> ticketChatBots(User actor) {
        if (actor.hasRole("ROLE_ADMIN") || actor.hasPermission(Permission.ADMIN_MANAGE_TICKETS)
                || actor.hasPermission(Permission.ADMIN_ALL_DEPARTMENTS)) {
            return chatBots.findAll().stream().sorted(Comparator.comparing(ChatBot::getName)).toList();
        }
        return managedChatBots(actor, Permission.DEPT_MANAGE_TICKETS);
    }

    /** Throws {@link SecurityException} for a chatbot outside {@link #reviewableChatBots}. */
    public void requireReviewer(User actor, long chatbotId) {
        if (actor.hasRole("ROLE_ADMIN") || actor.hasPermission(Permission.ADMIN_MANAGE_ACCESS)
                || actor.hasPermission(Permission.ADMIN_ALL_DEPARTMENTS)) {
            return;
        }
        boolean allowed = reviewableChatBots(actor).stream().anyMatch(b -> b.getId().equals(chatbotId));
        if (!allowed) {
            throw new SecurityException("شما مدیر این چت‌بات نیستید.");
        }
    }

    /**
     * Documents this person may read in this chatbot, or {@code null} when unrestricted.
     *
     * <p>Evaluation order:
     * <ol>
     *   <li>{@code ROLE_ADMIN}, {@code ADMIN_ALL_DEPARTMENTS}, explicit chatbot managers, and department managers
     *       of this chatbot are never limited.</li>
     *   <li>Document-level exclusive audience restrictions ({@code restricted_audience = TRUE}) filter out
     *       confidential files unless explicitly opened to the user or one of their role groups.</li>
     *   <li>Per-user allowlist ({@code chatbot_members.all_documents = FALSE}) restricts retrieval to the user's
     *       permitted categories and single documents.</li>
     *   <li>Otherwise (if the user has no personal {@code all_documents = TRUE} override), per-role-group allowlists
     *       ({@code chatbot_role_limits.all_documents = FALSE}) apply.</li>
     * </ol>
     */
    @Transactional(readOnly = true)
    public Set<Long> allowedDocuments(User user, ChatBot bot) {
        if (user == null || user.getId() == null || bot == null || bot.getId() == null
                || user.hasRole("ROLE_ADMIN")
                || user.hasPermission(Permission.ADMIN_ALL_DEPARTMENTS)
                || access.managedChatbots(user.getId()).contains(bot.getId())
                || isDepartmentManagerOf(user, bot)) {
            return null;
        }

        Set<Long> roleIds = user.getRoles() == null ? Set.of()
                : user.getRoles().stream().map(Role::getId).filter(Objects::nonNull).collect(Collectors.toSet());

        Set<Long> userAllowed = access.allowedDocuments(bot.getId(), user.getId());
        boolean explicitUnrestrictedUser = access.hasExplicitUnrestrictedMember(bot.getId(), user.getId());
        Set<Long> groupAllowed = (userAllowed != null || explicitUnrestrictedUser)
                ? null
                : access.allowedDocumentsForRoles(bot.getId(), roleIds);

        Set<Long> deptAllowed = null;
        // All documents given to a group are not taken away by a limited department.
        if (userAllowed == null && !explicitUnrestrictedUser && !access.hasUnrestrictedRole(bot.getId(), roleIds)
                && user.getDepartments() != null && !user.getDepartments().isEmpty()) {
            Set<Long> effectiveDeptIds = DepartmentHierarchyUtil
                    .expandWithDescendants(user.getDepartments(), departments.findAll(), true)
                    .stream().map(Department::getId).filter(Objects::nonNull).collect(Collectors.toSet());
            boolean inOwningDept = bot.getDepartment() != null && effectiveDeptIds.contains(bot.getDepartment().getId());
            boolean owningDeptHasExplicitRow = inOwningDept
                    && access.departmentsByChatbot().getOrDefault(bot.getId(), List.of()).contains(bot.getDepartment().getId());
            if (!inOwningDept || owningDeptHasExplicitRow) {
                deptAllowed = access.allowedDocumentsForDepartments(bot.getId(), effectiveDeptIds);
            }
        }

        Set<Long> restrictedDocs = access.restrictedDocumentIds(bot.getId());

        // Fast path: no user limit, no group limit, no department limit, and no restricted-audience documents.
        if (userAllowed == null && groupAllowed == null && deptAllowed == null && restrictedDocs.isEmpty()) {
            return null;
        }

        Set<Long> result;
        if (userAllowed != null) {
            result = new HashSet<>(userAllowed);
        } else if (groupAllowed != null || deptAllowed != null) {
            result = new HashSet<>();
            if (groupAllowed != null) result.addAll(groupAllowed);
            if (deptAllowed != null) result.addAll(deptAllowed);
        } else {
            result = new HashSet<>(access.allEnabledDocumentIds(bot.getId()));
        }

        if (!restrictedDocs.isEmpty()) {
            Set<Long> permittedRestricted = access.permittedRestrictedDocumentIds(bot.getId(), user.getId(), roleIds);
            for (Long docId : restrictedDocs) {
                if (!permittedRestricted.contains(docId)) {
                    result.remove(docId);
                }
            }
        }
        return result;
    }

    /**
     * Strictly explicit, enabled, non-global, unrestricted document IDs directly assigned to {@code bot}.
     * Never returns {@code null} (an unrestricted sentinel) so anonymous visitors can never reach
     * global, restricted, or tag-overlapping internal documents (A01).
     */
    @Transactional(readOnly = true)
    public Set<Long> publicDocuments(ChatBot bot) {
        if (bot == null || bot.getId() == null) return Set.of();
        return access.allPublicUnrestrictedDocumentIds(bot.getId());
    }

    // ── Settings of a chatbot (full administrator) ────────────────────────────

    public Map<Long, List<Long>> departmentsByChatbot() {
        return access.departmentsByChatbot();
    }

    public Map<Long, List<String>> managersByChatbot() {
        return access.managersByChatbot();
    }

    /** Manager summaries (username + full name) keyed by chatbot ID for the chatbot settings dialog. */
    @Transactional(readOnly = true)
    public Map<Long, List<ChatbotAccessRepository.ManagerCandidate>> managerSummariesByChatbot() {
        return access.managerSummariesByChatbot();
    }

    /** Searches active user accounts for the chatbot-manager picker (full administrators only). */
    @Transactional(readOnly = true)
    public List<ChatbotAccessRepository.ManagerCandidate> findManagerCandidates(User actor, String q) {
        if (actor == null || (!actor.hasRole("ROLE_ADMIN") && !actor.hasPermission(Permission.ADMIN_ALL_DEPARTMENTS))) {
            throw new SecurityException("فقط مدیر کل می‌تواند فهرست مدیران چت‌بات را جستجو کند.");
        }
        return access.findManagerCandidates(q, 20);
    }

    /** @param managerNames usernames or mobile numbers */
    @Transactional
    public void saveSettings(ChatBot bot, Collection<Long> departmentIds, Collection<String> managerNames) {
        Set<Long> further = new LinkedHashSet<>(departmentIds);
        // The owner needs no row. An existing one limits its documents and is changed only on the access page.
        long owner = bot.getDepartment().getId();
        if (access.departmentsByChatbot().getOrDefault(bot.getId(), List.of()).contains(owner)) {
            further.add(owner);
        } else {
            further.remove(owner);
        }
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

    /** Single documents of each limited member, for the list and the dialog. */
    public Map<Long, List<DocumentItem>> documentsByMember(Collection<Member> members) {
        return access.documentsByMember(members.stream().map(Member::id).toList());
    }

    /** Documents of the chatbot for the access dialog. */
    @Transactional(readOnly = true)
    public List<DocumentItem> findDocuments(User actor, long chatbotId, String q) {
        requireReviewer(actor, chatbotId);
        return access.findDocuments(chatbotId, q, SUGGESTIONS);
    }

    /**
     * Returns ONLY the categories that have documents in {@code chatbotId} (with counts) and ONLY
     * the documents belonging to {@code chatbotId}, so the access dialog never lists unrelated files.
     */
    @Transactional(readOnly = true)
    public ScopeOptions scopeOptions(User actor, long chatbotId) {
        requireReviewer(actor, chatbotId);
        return new ScopeOptions(
                access.categoriesForChatbot(chatbotId),
                access.findDocuments(chatbotId, "", MAX_SINGLE_DOCUMENTS));
    }

    /**
     * Accounts for the access dialog. The full administrator searches all of them. A manager finds only persons of the
     * own departments and of the departments of the chatbot, and still enters anybody else by the exact name or number.
     */
    @Transactional(readOnly = true)
    public List<Person> findPeople(User actor, long chatbotId, String q) {
        requireReviewer(actor, chatbotId);
        return access.findPeople(chatbotId, q, actor.hasRole("ROLE_ADMIN") ? null : searchableDepartments(actor, chatbotId), SUGGESTIONS);
    }

    private Set<Long> searchableDepartments(User manager, long chatbotId) {
        Set<Long> ids = new LinkedHashSet<>(access.departmentsByChatbot().getOrDefault(chatbotId, List.of()));
        chatBots.findById(chatbotId).map(ChatBot::getDepartment).ifPresent(owner -> ids.add(owner.getId()));
        DepartmentHierarchyUtil.expandWithDescendants(manager.getDepartments(), departments.findAll(), true)
                .forEach(department -> ids.add(department.getId()));
        return ids;
    }

    /** Gives an existing account access, or changes its limit. */
    @Transactional
    public void grant(User actor, long chatbotId, User person, DocumentLimit limit) {
        requireReviewer(actor, chatbotId);
        requireLimit(chatbotId, limit);
        access.saveMember(chatbotId, person.getId(), limit, actor.getUsername());
        log.info("Chatbot access granted: chatbotId={}, userId={}, {}, actor={}", chatbotId, person.getId(), limit, actor.getUsername());
    }

    /** Finds the person by username or mobile number. */
    @Transactional
    public void grantByName(User actor, long chatbotId, String account, DocumentLimit limit) {
        requireReviewer(actor, chatbotId);
        grant(actor, chatbotId, account(account == null ? "" : account.strip()), limit);
    }

    /** The whole text must match. {@link #findPeople} offers the names that this actor may see. */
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
    public void changeLimit(User actor, long memberId, DocumentLimit limit) {
        Member member = member(memberId);
        requireReviewer(actor, member.chatbotId());
        requireLimit(member.chatbotId(), limit);
        // Update ONLY document limits in SQL so a concurrent disable/block is never overwritten (A25).
        access.updateMemberLimitOnly(memberId, limit, actor.getUsername());
        log.info("Chatbot access changed: memberId={}, {}, actor={}", memberId, limit, actor.getUsername());
    }

    /** Ends the own access. Access through a department stays. */
    @Transactional
    public void remove(User actor, long memberId) {
        Member member = member(memberId);
        requireReviewer(actor, member.chatbotId());
        access.deleteMember(memberId);
        log.info("Chatbot access removed: chatbotId={}, userId={}, actor={}", member.chatbotId(), member.userId(), actor.getUsername());
    }

    /** Toggles whether a user is enabled or blocked from accessing a chatbot (overrides department access). */
    @Transactional
    public boolean toggleMemberAccess(User actor, long memberId) {
        Member member = member(memberId);
        requireReviewer(actor, member.chatbotId());
        boolean next = access.toggleMemberAccess(memberId, actor.getUsername());
        log.info("Chatbot access toggled: memberId={}, chatbotId={}, userId={}, enabled={}, actor={}",
                memberId, member.chatbotId(), member.userId(), next, actor.getUsername());
        return next;
    }

    /** Grants or explicitly blocks a user's access to a chatbot. A block keeps the document limit for a later release. */
    @Transactional
    public void grantByName(User actor, long chatbotId, String account, DocumentLimit limit, boolean accessEnabled) {
        requireReviewer(actor, chatbotId);
        if (accessEnabled) {
            requireLimit(chatbotId, limit);
        }
        User person = account(account == null ? "" : account.strip());
        if (accessEnabled) {
            access.saveMember(chatbotId, person.getId(), limit, actor.getUsername());
        } else {
            access.blockMember(chatbotId, person.getId(), actor.getUsername());
        }
        log.info("Chatbot access saved: chatbotId={}, userId={}, enabled={}, actor={}",
                chatbotId, person.getId(), accessEnabled, actor.getUsername());
    }

    // ── Role-Group Document Limits ────────────────────────────────────────────

    @Transactional(readOnly = true)
    public PageView<RoleLimit> roleLimits(Collection<ChatBot> scope, String q, int page) {
        List<Long> ids = scope.stream().map(ChatBot::getId).toList();
        return PageView.load(q, page, p -> new PageImpl<>(access.roleLimits(ids, q, p.getPageSize(), p.getOffset()), p,
                access.countRoleLimits(ids, q)));
    }

    public Map<Long, List<Long>> categoriesByRoleLimit(Collection<RoleLimit> limits) {
        return access.categoriesByRoleLimit(limits.stream().map(RoleLimit::id).toList());
    }

    public Map<Long, List<DocumentItem>> documentsByRoleLimit(Collection<RoleLimit> limits) {
        return access.documentsByRoleLimit(limits.stream().map(RoleLimit::id).toList());
    }

    @Transactional
    public void saveRoleLimit(User actor, long chatbotId, long roleId, DocumentLimit limit) {
        requireReviewer(actor, chatbotId);
        Role role = roleRepository.findById(roleId)
                .orElseThrow(() -> new IllegalArgumentException("گروه دسترسی انتخاب‌شده یافت نشد."));
        if ("ROLE_ADMIN".equals(role.getName())) {
            throw new IllegalArgumentException("دسترسی مدیر کل سامانه قابل محدود کردن نیست.");
        }
        requireLimit(chatbotId, limit);
        access.saveRoleLimit(chatbotId, roleId, limit, actor.getUsername());
        log.info("Role document limit saved: chatbotId={}, roleId={}, {}, actor={}", chatbotId, roleId, limit, actor.getUsername());
    }

    @Transactional
    public void deleteRoleLimit(User actor, long limitId) {
        RoleLimit current = access.roleLimit(limitId)
                .orElseThrow(() -> new IllegalArgumentException("این محدودیت گروهی دیگر وجود ندارد."));
        requireReviewer(actor, current.chatbotId());
        access.deleteRoleLimit(limitId);
        log.info("Role document limit deleted: id={}, chatbotId={}, roleId={}, actor={}",
                limitId, current.chatbotId(), current.roleId(), actor.getUsername());
    }

    // ── Department Access & Document Limits (V17) ─────────────────────────────

    @Transactional(readOnly = true)
    public PageView<DepartmentAccess> departmentAccess(Collection<ChatBot> scope, String q, int page) {
        List<Long> ids = scope.stream().map(ChatBot::getId).toList();
        return PageView.load(q, page, p -> new PageImpl<>(
                access.departmentAccess(ids, q, p.getPageSize(), p.getOffset()),
                p, access.countDepartmentAccess(ids, q)));
    }

    public Map<String, List<Long>> categoriesByDepartmentAccess(Collection<DepartmentAccess> rows) {
        return access.categoriesByDepartmentAccess(rows);
    }

    public Map<String, List<DocumentItem>> documentsByDepartmentAccess(Collection<DepartmentAccess> rows) {
        return access.documentsByDepartmentAccess(rows);
    }

    @Transactional
    public void saveDepartmentAccess(User actor, long chatbotId, long departmentId, DocumentLimit limit) {
        requireReviewer(actor, chatbotId);
        departments.findById(departmentId)
                .orElseThrow(() -> new IllegalArgumentException("واحد سازمانی انتخاب‌شده یافت نشد."));
        requireLimit(chatbotId, limit);
        access.saveDepartmentAccess(chatbotId, departmentId, limit, actor.getUsername());
        log.info("Department chatbot access saved: chatbotId={}, deptId={}, {}, actor={}",
                chatbotId, departmentId, limit, actor.getUsername());
    }

    @Transactional
    public void deleteDepartmentAccess(User actor, long chatbotId, long departmentId) {
        requireReviewer(actor, chatbotId);
        access.deleteDepartmentAccess(chatbotId, departmentId);
        log.info("Department chatbot access removed: chatbotId={}, deptId={}, actor={}",
                chatbotId, departmentId, actor.getUsername());
    }

    // ── Document-Level Exclusive Audience ─────────────────────────────────────

    public Map<Long, List<Long>> allowedRolesByDocument(Collection<KnowledgeDocument> documents) {
        return access.allowedRolesByDocument(documents.stream().map(KnowledgeDocument::getId).toList());
    }

    public Map<Long, List<String>> allowedUsersByDocument(Collection<KnowledgeDocument> documents) {
        return access.allowedUsersByDocument(documents.stream().map(KnowledgeDocument::getId).toList());
    }

    /** Pre-validated audience payload resolved before any relational or vector write (A02). */
    public record ValidatedAudience(boolean restricted, Set<Long> roleIds, Set<Long> userIds) {}

    /** Validates roles and usernames for a document audience update without mutating database state (A02). */
    @Transactional(readOnly = true)
    public ValidatedAudience validateDocumentAudience(boolean restricted, Collection<Long> roleIds, Collection<String> usernames) {
        Set<Long> validRoles = roleIds == null ? Set.of() : new LinkedHashSet<>(roleIds);
        Set<Long> validUsers = new LinkedHashSet<>();
        if (restricted && usernames != null) {
            for (String raw : usernames) {
                String trimmed = raw == null ? "" : raw.strip();
                if (!trimmed.isEmpty()) {
                    validUsers.add(account(trimmed).getId());
                }
            }
        }
        if (roleRepository.findAllById(validRoles).size() != validRoles.size()) {
            throw new IllegalArgumentException("گروه دسترسی انتخاب‌شده یافت نشد.");
        }
        if (restricted && validRoles.isEmpty() && validUsers.isEmpty()) {
            throw new IllegalArgumentException("برای محدود کردن سند، حداقل یک گروه یا یک کاربر مجاز را مشخص کنید.");
        }
        return new ValidatedAudience(restricted, validRoles, validUsers);
    }

    /** Persists a pre-validated audience inside the caller's existing transaction (A02). */
    @Transactional
    public void applyValidatedDocumentAudience(long documentId, ValidatedAudience audience) {
        access.replaceDocumentAudience(documentId, audience.restricted(), audience.roleIds(), audience.userIds());
        log.info("Document audience updated: docId={}, restricted={}, roles={}, users={}",
                documentId, audience.restricted(), audience.roleIds(), audience.userIds());
    }

    @Transactional
    public void saveDocumentAudience(long documentId, boolean restricted, Collection<Long> roleIds, Collection<String> usernames) {
        ValidatedAudience validated = validateDocumentAudience(restricted, roleIds, usernames);
        applyValidatedDocumentAudience(documentId, validated);
    }

    private Member member(long id) {
        return access.member(id).orElseThrow(() -> new IllegalArgumentException("این دسترسی دیگر وجود ندارد."));
    }

    void requireLimit(long chatbotId, DocumentLimit limit) {
        if (!limit.allDocuments() && limit.categoryIds().isEmpty() && limit.documentIds().isEmpty()) {
            throw new IllegalArgumentException("برای دسترسی محدود، حداقل یک دسته یا یک سند را انتخاب کنید.");
        }
        if (limit.documentIds().size() > MAX_SINGLE_DOCUMENTS) {
            throw new IllegalArgumentException("حداکثر ۲۰۰ سند را می‌توان جداگانه انتخاب کرد. برای تعداد بیشتر یک دسته بسازید.");
        }
        requireCategories(limit.categoryIds());
        if (!access.areDocumentsOf(chatbotId, limit.documentIds())) {
            throw new IllegalArgumentException("یکی از سندهای انتخاب‌شده حذف شده یا به این چت‌بات اختصاص ندارد.");
        }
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
