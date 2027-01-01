package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.entity.ChatbotRoleGrant;
import com.hnp.privatechatbot.entity.Role;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.repository.ChatBotRepository;
import com.hnp.privatechatbot.repository.ChatbotRoleGrantRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;
import java.util.stream.Collectors;

/**
 * Central service managing and evaluating per-chatbot delegated management grants ({@link ChatbotRoleGrant}).
 *
 * <p>Projects three synthetic Spring Security authorities onto authenticated principals whenever at least
 * one assigned group grants a capability for a specific chatbot:
 * <ul>
 *   <li>{@link #AUTHORITY_BOT_MANAGE_RAG} — Unlocks {@code /admin/documents} scoped to granted chatbots</li>
 *   <li>{@link #AUTHORITY_BOT_EDIT_SETTINGS} — Unlocks {@code /admin/chatbots} in restricted settings mode</li>
 *   <li>{@link #AUTHORITY_BOT_AUDIT_CHATS} — Unlocks {@code /admin/chats} filtered strictly to granted chatbots</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ChatbotDelegationService {

    public static final String AUTHORITY_BOT_MANAGE_RAG    = "BOT_GRANT_MANAGE_RAG";
    public static final String AUTHORITY_BOT_EDIT_SETTINGS = "BOT_GRANT_EDIT_SETTINGS";
    public static final String AUTHORITY_BOT_AUDIT_CHATS   = "BOT_GRANT_AUDIT_CHATS";
    /** Manager of at least one chatbot. Opens {@code /admin/access} for exactly those chatbots. */
    public static final String AUTHORITY_BOT_MANAGER       = "BOT_MANAGER";

    /** Value object describing desired capabilities for a single (role, chatbot) pair. */
    public record GrantSpec(Long chatbotId, boolean canManageRag, boolean canEditSettings, boolean canAuditChats) {
        public boolean hasAny() {
            return canManageRag || canEditSettings || canAuditChats;
        }
    }

    private final ChatbotRoleGrantRepository grantRepository;
    private final ChatBotRepository chatBotRepository;

    /** Absent in unit tests, which then know only group grants. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ChatbotAccessService accessService;

    /** Loads all active grants across all roles keyed by {@code roleId}. */
    @Transactional(readOnly = true)
    public Map<Long, List<ChatbotRoleGrant>> grantsByRole() {
        return grantRepository.findAllWithRoleAndChatBot().stream()
                .collect(Collectors.groupingBy(
                        g -> g.getRole().getId(),
                        LinkedHashMap::new,
                        Collectors.toList()
                ));
    }

    /** Replaces the delegated chatbot grants of a group atomically. */
    @Transactional
    public void replaceRoleGrants(Role role, Collection<GrantSpec> specs) {
        if (role == null || role.getId() == null) {
            return;
        }
        grantRepository.deleteByRoleId(role.getId());
        grantRepository.flush();

        if (specs == null || specs.isEmpty() || "ROLE_ADMIN".equals(role.getName())) {
            return;
        }

        List<GrantSpec> activeSpecs = specs.stream()
                .filter(Objects::nonNull)
                .filter(s -> s.chatbotId() != null && s.hasAny())
                .toList();
        if (activeSpecs.isEmpty()) {
            return;
        }

        Map<Long, ChatBot> botsById = chatBotRepository.findAllById(
                activeSpecs.stream().map(GrantSpec::chatbotId).collect(Collectors.toSet())
        ).stream().collect(Collectors.toMap(ChatBot::getId, b -> b));

        List<ChatbotRoleGrant> toSave = new ArrayList<>();
        Set<Long> seenBots = new HashSet<>();
        for (GrantSpec spec : activeSpecs) {
            if (!seenBots.add(spec.chatbotId())) {
                continue;
            }
            ChatBot bot = botsById.get(spec.chatbotId());
            if (bot == null) {
                continue;
            }
            toSave.add(new ChatbotRoleGrant(
                    role, bot, spec.canManageRag(), spec.canEditSettings(), spec.canAuditChats()));
        }
        if (!toSave.isEmpty()) {
            grantRepository.saveAll(toSave);
            log.info("Saved {} per-chatbot grant(s) for role id={} ({})",
                    toSave.size(), role.getId(), role.getName());
        }
    }

    /** Copies all per-chatbot grants from {@code sourceRoleId} onto a newly cloned {@code targetRole}. */
    @Transactional
    public void cloneGrants(Long sourceRoleId, Role targetRole) {
        if (sourceRoleId == null || targetRole == null || targetRole.getId() == null) {
            return;
        }
        List<ChatbotRoleGrant> sourceGrants = grantRepository.findByRoleId(sourceRoleId);
        if (sourceGrants.isEmpty()) {
            return;
        }
        List<ChatbotRoleGrant> copies = sourceGrants.stream()
                .filter(ChatbotRoleGrant::hasAnyCapability)
                .map(g -> new ChatbotRoleGrant(
                        targetRole,
                        g.getChatBot(),
                        g.isCanManageRag(),
                        g.isCanEditSettings(),
                        g.isCanAuditChats()))
                .toList();
        if (!copies.isEmpty()) {
            grantRepository.saveAll(copies);
        }
    }

    /** True when the group manages at least one chatbot. */
    @Transactional(readOnly = true)
    public boolean hasGrants(Long roleId) {
        return !grantRepository.findByRoleId(roleId).isEmpty();
    }

    /** Removes any grants pointing to a chatbot before the chatbot is deleted. */
    @Transactional
    public void deleteGrantsForChatBot(Long chatbotId) {
        if (chatbotId != null) {
            grantRepository.deleteByChatBotId(chatbotId);
        }
    }

    /** Resolves synthetic Spring Security authority strings for a user's active per-chatbot grants. */
    @Transactional(readOnly = true)
    public Set<String> resolveGrantedAuthorities(User user) {
        if (user == null || user.getId() == null) {
            return Collections.emptySet();
        }
        List<ChatbotRoleGrant> roleGrants = groupGrants(user);
        List<ChatBot> directManaged = managed(user);
        if (roleGrants.isEmpty() && directManaged.isEmpty()) {
            return Collections.emptySet();
        }
        Set<String> out = new LinkedHashSet<>(4);
        for (ChatbotRoleGrant g : roleGrants) {
            if (g.isCanManageRag()) out.add(AUTHORITY_BOT_MANAGE_RAG);
            if (g.isCanEditSettings()) out.add(AUTHORITY_BOT_EDIT_SETTINGS);
            if (g.isCanAuditChats()) out.add(AUTHORITY_BOT_AUDIT_CHATS);
        }
        if (!directManaged.isEmpty()) {
            out.add(AUTHORITY_BOT_MANAGE_RAG);
            out.add(AUTHORITY_BOT_MANAGER);
        }
        return out;
    }

    /** Returns chatbot IDs for which the user holds delegated RAG document management rights. */
    @Transactional(readOnly = true)
    public Set<Long> ragManagedChatbotIds(User user) {
        return loadGrantsForUser(user).stream()
                .filter(ChatbotRoleGrant::isCanManageRag)
                .map(g -> g.getChatBot().getId())
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    /** Returns chatbot entities for which the user holds delegated RAG document management rights. */
    @Transactional(readOnly = true)
    public List<ChatBot> ragManagedChatbots(User user) {
        return loadGrantsForUser(user).stream()
                .filter(ChatbotRoleGrant::isCanManageRag)
                .map(ChatbotRoleGrant::getChatBot)
                .collect(Collectors.collectingAndThen(
                        Collectors.toMap(ChatBot::getId, b -> b, (a, b) -> a, LinkedHashMap::new),
                        m -> new ArrayList<>(m.values())
                ));
    }

    /** Returns chatbot IDs for which the user holds delegated operational settings edit rights. */
    @Transactional(readOnly = true)
    public Set<Long> settingsEditableChatbotIds(User user) {
        return loadGrantsForUser(user).stream()
                .filter(ChatbotRoleGrant::isCanEditSettings)
                .map(g -> g.getChatBot().getId())
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    /** Returns chatbot entities for which the user holds delegated operational settings edit rights. */
    @Transactional(readOnly = true)
    public List<ChatBot> settingsEditableChatbots(User user) {
        return loadGrantsForUser(user).stream()
                .filter(ChatbotRoleGrant::isCanEditSettings)
                .map(ChatbotRoleGrant::getChatBot)
                .collect(Collectors.collectingAndThen(
                        Collectors.toMap(ChatBot::getId, b -> b, (a, b) -> a, LinkedHashMap::new),
                        m -> new ArrayList<>(m.values())
                ));
    }

    /** Returns chatbot IDs for which the user holds delegated conversation audit rights. */
    @Transactional(readOnly = true)
    public Set<Long> chatAuditableChatbotIds(User user) {
        return loadGrantsForUser(user).stream()
                .filter(ChatbotRoleGrant::isCanAuditChats)
                .map(g -> g.getChatBot().getId())
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    /** Returns all chatbot entities delegated to the user with any management capability (for chat access). */
    @Transactional(readOnly = true)
    public List<ChatBot> allDelegatedChatbots(User user) {
        return loadGrantsForUser(user).stream()
                .filter(ChatbotRoleGrant::hasAnyCapability)
                .map(ChatbotRoleGrant::getChatBot)
                .collect(Collectors.collectingAndThen(
                        Collectors.toMap(ChatBot::getId, b -> b, (a, b) -> a, LinkedHashMap::new),
                        m -> new ArrayList<>(m.values())
                ));
    }

    /** True when the person manages a chatbot without a group. */
    public boolean managesChatBots(User user) {
        return !managed(user).isEmpty();
    }

    private List<ChatBot> managed(User user) {
        return accessService == null ? List.of() : accessService.managedChatBots(user);
    }

    /** A manager of one chatbot has the same document rights as a group with that grant. The extra rows are not stored. */
    private List<ChatbotRoleGrant> loadGrantsForUser(User user) {
        List<ChatbotRoleGrant> grants = new ArrayList<>(groupGrants(user));
        managed(user).forEach(bot -> grants.add(new ChatbotRoleGrant(null, bot, true, false, false)));
        return grants;
    }

    private List<ChatbotRoleGrant> groupGrants(User user) {
        if (user == null || user.getRoles() == null || user.getRoles().isEmpty()) {
            return Collections.emptyList();
        }
        Set<Long> roleIds = user.getRoles().stream()
                .map(Role::getId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        if (roleIds.isEmpty()) {
            return Collections.emptyList();
        }
        return grantRepository.findByRoleIds(roleIds);
    }
}
