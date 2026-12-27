package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.entity.ChatMessage;
import com.hnp.privatechatbot.entity.ChatSession;
import com.hnp.privatechatbot.entity.Department;
import com.hnp.privatechatbot.entity.Role;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.repository.ChatBotRepository;
import com.hnp.privatechatbot.repository.ChatMessageRepository;
import com.hnp.privatechatbot.repository.ChatSessionRepository;
import com.hnp.privatechatbot.repository.DepartmentRepository;
import com.hnp.privatechatbot.repository.RoleRepository;
import com.hnp.privatechatbot.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.WebApplicationContext;

import java.time.LocalDateTime;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * Integration tests for soft-delete conversation archiving, strict {@code ROLE_ADMIN}-only archive visibility,
 * retention policy configuration ({@code 0}, {@code -1}, {@code N >= 1}), and nightly archive purging.
 */
@SpringBootTest
@Transactional
class ChatSessionArchiveTest {

    @Autowired private WebApplicationContext context;
    @Autowired private ChatService chatService;
    @Autowired private ChatArchiveRetentionService archiveRetentionService;
    @Autowired private AppSettingService appSettingService;
    @Autowired private ChatSessionRepository sessionRepository;
    @Autowired private ChatMessageRepository messageRepository;
    @Autowired private ChatBotRepository chatBotRepository;
    @Autowired private DepartmentRepository departmentRepository;
    @Autowired private RoleRepository roleRepository;
    @Autowired private UserRepository userRepository;

    private MockMvc mvc() {
        return MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
    }

    private Department createDepartment(String name) {
        Department d = new Department();
        d.setName(name);
        d.setActive(true);
        return departmentRepository.save(d);
    }

    private ChatBot createBot(Department dept, String name) {
        ChatBot bot = new ChatBot();
        bot.setName(name);
        bot.setDepartment(dept);
        bot.setActive(true);
        return chatBotRepository.save(bot);
    }

    private User createUser(Department dept, String username) {
        Role userRole = roleRepository.findByName("ROLE_USER").orElseThrow();
        User u = new User();
        u.setUsername(username);
        u.setPassword("{noop}secret");
        u.setFullName("Test " + username);
        u.setEnabled(true);
        u.setRoles(Set.of(userRole));
        u.setDepartments(Set.of(dept));
        return userRepository.save(u);
    }

    private ChatSession createSessionWithMessage(User user, ChatBot bot, String title, String content) {
        ChatSession s = new ChatSession();
        s.setUser(user);
        s.setChatBot(bot);
        s.setTitle(title);
        s.setPinned(true);
        s = sessionRepository.save(s);

        ChatMessage msg = new ChatMessage();
        msg.setSession(s);
        msg.setRole(ChatMessage.Role.USER);
        msg.setContent(content);
        msg.setInputTokens(12);
        messageRepository.save(msg);
        return s;
    }

    @Test
    void retentionZeroHardDeletesImmediatelyOnUserDelete() {
        Department dept = createDepartment("Archive Zero Dept");
        ChatBot bot = createBot(dept, "Archive Zero Bot");
        User owner = createUser(dept, "arch_zero_user");
        ChatSession session = createSessionWithMessage(owner, bot, "Delete immediately", "secret text");

        appSettingService.updateChatArchiveRetentionDays(0, "admin");
        chatService.deleteSession(session.getId(), owner);
        sessionRepository.flush();

        assertThat(sessionRepository.findById(session.getId())).isEmpty();
        assertThat(sessionRepository.countByArchivedAtIsNotNull()).isZero();
    }

    @Test
    void retentionNegativeOneArchivesAndNeverPurgesAndHidesFromUser() {
        Department dept = createDepartment("Archive Forever Dept");
        ChatBot bot = createBot(dept, "Archive Forever Bot");
        User owner = createUser(dept, "arch_forever_user");
        ChatSession session = createSessionWithMessage(owner, bot, "Archived Forever Title", "sensitive body");
        Long messageId = messageRepository.findBySessionOrderByCreatedAtAsc(session).getFirst().getId();

        appSettingService.updateChatArchiveRetentionDays(-1, "admin");
        chatService.deleteSession(session.getId(), owner);
        sessionRepository.flush();

        // Owner can no longer list, search, load, or export messages from the archived session.
        assertThat(chatService.getUserSessions(owner, bot)).isEmpty();
        assertThat(chatService.getAllUserSessions(owner)).isEmpty();
        assertThat(sessionRepository.searchUserSessions(owner, bot, "Archived")).isEmpty();
        assertThat(sessionRepository.findByIdAndUser(session.getId(), owner)).isEmpty();
        assertThat(messageRepository.findOwnedByUser(messageId, owner)).isEmpty();
        assertThatThrownBy(() -> chatService.getSession(session.getId(), owner))
                .isInstanceOf(IllegalArgumentException.class);

        // Session stays in the database archive, unpinned, with archivedAt & archivedBy populated.
        ChatSession stored = sessionRepository.findById(session.getId()).orElseThrow();
        assertThat(stored.isArchived()).isTrue();
        assertThat(stored.isPinned()).isFalse();
        assertThat(stored.getArchivedBy()).isEqualTo("arch_forever_user");

        // Even if it were 5 years old, retention -1 keeps it untouched during nightly purge.
        stored.setArchivedAt(LocalDateTime.now().minusDays(1800));
        sessionRepository.saveAndFlush(stored);

        int purged = archiveRetentionService.purgeExpiredArchivedSessions();
        assertThat(purged).isZero();
        assertThat(sessionRepository.findById(session.getId())).isPresent();
    }

    @Test
    void retentionPositiveDaysPurgesOnlyExpiredArchivedSessionsNightly() {
        Department dept = createDepartment("Archive Nightly Dept");
        ChatBot bot = createBot(dept, "Archive Nightly Bot");
        User owner = createUser(dept, "arch_nightly_user");

        ChatSession recent = createSessionWithMessage(owner, bot, "Recent Archived", "recent msg");
        ChatSession expired = createSessionWithMessage(owner, bot, "Old Archived", "old msg");
        ChatSession active = createSessionWithMessage(owner, bot, "Still Active", "active msg");

        appSettingService.updateChatArchiveRetentionDays(30, "admin");
        chatService.deleteSession(recent.getId(), owner);
        chatService.deleteSession(expired.getId(), owner);
        sessionRepository.flush();

        // Backdate 'expired' to 31 days ago and 'recent' to 5 days ago.
        ChatSession recentRow = sessionRepository.findById(recent.getId()).orElseThrow();
        recentRow.setArchivedAt(LocalDateTime.now().minusDays(5));
        sessionRepository.save(recentRow);

        ChatSession expiredRow = sessionRepository.findById(expired.getId()).orElseThrow();
        expiredRow.setArchivedAt(LocalDateTime.now().minusDays(31));
        sessionRepository.saveAndFlush(expiredRow);

        int purged = archiveRetentionService.purgeExpiredArchivedSessions();

        assertThat(purged).isEqualTo(1);
        assertThat(sessionRepository.findById(expired.getId())).isEmpty();
        assertThat(sessionRepository.findById(recent.getId())).isPresent();
        assertThat(sessionRepository.findById(active.getId())).isPresent();

        // Switching policy to 0 clears any remaining archived sessions on the next nightly run, leaving active alone.
        appSettingService.updateChatArchiveRetentionDays(0, "admin");
        int cleared = archiveRetentionService.purgeExpiredArchivedSessions();
        assertThat(cleared).isEqualTo(1);
        assertThat(sessionRepository.findById(recent.getId())).isEmpty();
        assertThat(sessionRepository.findById(active.getId())).isPresent();
    }

    @Test
    @WithMockUser(username = "auditor", authorities = {"PERM_ADMIN_AUDIT_CHATS"})
    void nonAdminAuditorCannotViewOrInspectOrPurgeArchivedSessions() throws Exception {
        Department dept = createDepartment("Archive ACL Dept");
        ChatBot bot = createBot(dept, "Archive ACL Bot");
        User owner = createUser(dept, "arch_acl_user");
        ChatSession archived = createSessionWithMessage(owner, bot, "Hidden Secret Archive", "classified");
        ChatSession active = createSessionWithMessage(owner, bot, "Visible Active Session", "normal");

        appSettingService.updateChatArchiveRetentionDays(30, "admin");
        chatService.deleteSession(archived.getId(), owner);
        sessionRepository.flush();

        // Active audit view shows only active session and hides the archive tab.
        mvc().perform(get("/admin/chats"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Visible Active Session")))
                .andExpect(content().string(not(containsString("Hidden Secret Archive"))))
                .andExpect(content().string(not(containsString("آرشیو حذف‌شده‌ها"))));

        // Direct attempts to view archive tab, inspect archived sessionId, or purge it are all 403 Forbidden.
        mvc().perform(get("/admin/chats").param("view", "archived"))
                .andExpect(status().isForbidden());

        mvc().perform(get("/admin/chats").param("sessionId", String.valueOf(archived.getId())))
                .andExpect(status().isForbidden());

        mvc().perform(post("/admin/chats/" + archived.getId() + "/purge").with(csrf()))
                .andExpect(status().isForbidden());

        assertThat(sessionRepository.findById(archived.getId())).isPresent();
        assertThat(sessionRepository.findById(active.getId())).isPresent();
    }

    @Test
    @WithMockUser(username = "admin", roles = {"ADMIN"})
    void fullAdminCanViewInspectPurgeArchiveAndConfigureRetentionSetting() throws Exception {
        Department dept = createDepartment("Archive Admin Dept");
        ChatBot bot = createBot(dept, "Archive Admin Bot");
        User owner = createUser(dept, "arch_admin_user");
        ChatSession archived = createSessionWithMessage(owner, bot, "Admin Review Archive", "deleted message body");

        appSettingService.updateChatArchiveRetentionDays(30, "admin");
        chatService.deleteSession(archived.getId(), owner);
        sessionRepository.flush();

        // Admin sees archived session in archive tab and can inspect its transcript.
        mvc().perform(get("/admin/chats").param("view", "archived").param("sessionId", String.valueOf(archived.getId())))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Admin Review Archive")))
                .andExpect(content().string(containsString("deleted message body")))
                .andExpect(content().string(containsString("آرشیو حذف‌شده")));

        // Admin can manually purge the archived session.
        mvc().perform(post("/admin/chats/" + archived.getId() + "/purge").with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/admin/chats?view=archived"));

        assertThat(sessionRepository.findById(archived.getId())).isEmpty();

        // Admin can update retention days via /admin/settings/chat-archive (-1, 0, 15) and invalid -2 is rejected.
        mvc().perform(post("/admin/settings/chat-archive").with(csrf()).param("chatArchiveRetentionDays", "-1"))
                .andExpect(status().is3xxRedirection())
                .andExpect(flash().attributeExists("success"));
        assertThat(appSettingService.getChatArchiveRetentionDays()).isEqualTo(-1);

        mvc().perform(post("/admin/settings/chat-archive").with(csrf()).param("chatArchiveRetentionDays", "1"))
                .andExpect(status().is3xxRedirection())
                .andExpect(flash().attributeExists("success"));
        assertThat(appSettingService.getChatArchiveRetentionDays()).isEqualTo(1);

        mvc().perform(post("/admin/settings/chat-archive").with(csrf()).param("chatArchiveRetentionDays", "-2"))
                .andExpect(status().is3xxRedirection())
                .andExpect(flash().attributeExists("error"));
        assertThat(appSettingService.getChatArchiveRetentionDays()).isEqualTo(1);
    }
}
