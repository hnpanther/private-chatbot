package com.hnp.privatechatbot.controller;

import com.hnp.privatechatbot.dto.RagCitationDto;
import com.hnp.privatechatbot.entity.*;
import com.hnp.privatechatbot.repository.*;
import com.hnp.privatechatbot.service.ChatService;
import com.hnp.privatechatbot.service.RoleService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Reply ratings through the real security chain, migrations and templates. */
@SpringBootTest(properties = "spring.jpa.open-in-view=false")
class FeedbackControllerTest {

    @Autowired WebApplicationContext wac;
    @Autowired RoleRepository roles;
    @Autowired RoleService roleService;
    @Autowired UserRepository users;
    @Autowired DepartmentRepository departments;
    @Autowired ChatBotRepository bots;
    @Autowired ChatSessionRepository sessions;
    @Autowired ChatMessageRepository messages;
    @Autowired MessageFeedbackRepository feedback;
    @Autowired ChatService chatService;

    private MockMvc mvc;
    private String tag;
    private ChatBot bot;
    private User owner;
    private ChatSession session;
    private ChatMessage reply;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(wac).apply(SecurityMockMvcConfigurers.springSecurity()).build();
        feedback.deleteAll();
        tag = UUID.randomUUID().toString().substring(0, 8);
        Department department = new Department();
        department.setName("Feedback " + tag);
        department = departments.save(department);
        bot = new ChatBot();
        bot.setName("Feedback bot " + tag);
        bot.setDepartment(department);
        bot = bots.save(bot);
        owner = account("owner-" + tag, roles.findByName("ROLE_USER").orElseThrow(), department);
        session = new ChatSession();
        session.setUser(owner);
        session.setChatBot(bot);
        session.setTitle("Deposit");
        session = sessions.save(session);
        message(ChatMessage.Role.USER, "سؤال قدیمی", 4);
        message(ChatMessage.Role.ASSISTANT, "پاسخ قدیمی", 3);
        message(ChatMessage.Role.USER, "سپرده چقدر است؟", 2);
        reply = message(ChatMessage.Role.ASSISTANT, "مبلغ <b>۵</b> ریال", 1);
    }

    @Test
    void regularUserRatesChangesAndWithdraws() throws Exception {
        rate(owner, reply.getId(), "{\"helpful\":false,\"reason\":\"WRONG_SOURCE\",\"comment\":\" صفحه ۲ \"}", 200);

        MessageFeedback row = feedback.findByMessageId(reply.getId()).orElseThrow();
        assertThat(row.getQuestion()).isEqualTo("سپرده چقدر است؟");
        assertThat(row.getReason()).isEqualTo(FeedbackReason.WRONG_SOURCE);
        assertThat(row.getComment()).isEqualTo("صفحه ۲");
        mvc.perform(get("/chat/" + bot.getId()).param("sessionId", session.getId().toString()).with(as(owner)))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("data-rating=\"false\"")))
                .andExpect(content().string(containsString("feedbackDialog")));

        rate(owner, reply.getId(), "{\"helpful\":true}", 200);
        assertThat(feedback.count()).isEqualTo(1);
        assertThat(feedback.findByMessageId(reply.getId()).orElseThrow().getReason()).isNull();

        mvc.perform(delete(path(reply.getId())).with(as(owner)).with(csrf())).andExpect(status().isOk());
        assertThat(feedback.count()).isZero();
    }

    @Test
    void groupWithoutThePermissionHasNoButtonsAndIsRejected() throws Exception {
        Role clone = roleService.cloneRole(roles.findByName("ROLE_USER").orElseThrow().getId(),
                "Silent " + tag, "SILENT_" + tag, null);
        assertThat(clone.getEffectivePermissions()).contains(Permission.CHAT_FEEDBACK);
        roleService.saveRole(clone.getId(), "Silent", null, null, List.of(Permission.CHAT_USE), null, null, null, List.of());
        owner.setRoles(new HashSet<>(Set.of(roles.findByName(clone.getName()).orElseThrow())));
        users.save(owner);

        mvc.perform(get("/chat/" + bot.getId()).param("sessionId", session.getId().toString()).with(as(owner)))
                .andExpect(status().isOk())
                .andExpect(content().string(not(containsString("id=\"feedbackDialog\""))));
        rate(owner, reply.getId(), "{\"helpful\":true}", 403);
        mvc.perform(delete(path(reply.getId())).with(as(owner)).with(csrf())).andExpect(status().isForbidden());
        assertThat(feedback.count()).isZero();
    }

    @Test
    void onlyTheOwnersAssistantReplyCanBeRated() throws Exception {
        User stranger = account("stranger-" + tag, roles.findByName("ROLE_USER").orElseThrow(), bot.getDepartment());
        rate(stranger, reply.getId(), "{\"helpful\":true}", 404);
        Long question = messages.findBySessionOrderByCreatedAtAsc(session).get(2).getId();
        rate(owner, question, "{\"helpful\":true}", 404);
        rate(owner, reply.getId(), "{}", 400);
        assertThat(feedback.count()).isZero();
    }

    @Test
    void reviewerSeesTheCaseAndAChangedRatingReturnsToTheQueue() throws Exception {
        rate(owner, reply.getId(), "{\"helpful\":false,\"reason\":\"INCOMPLETE\"}", 200);
        Long id = feedback.findByMessageId(reply.getId()).orElseThrow().getId();
        RequestPostProcessor reviewer = user("reviewer").authorities(
                () -> "ROLE_REVIEWER", () -> "PERM_ADMIN_REVIEW_FEEDBACK");

        mvc.perform(get("/admin/feedback").with(reviewer)).andExpect(status().isOk())
                .andExpect(content().string(containsString("سپرده چقدر است؟")))
                .andExpect(content().string(containsString("مبلغ &lt;b&gt;۵&lt;/b&gt; ریال")))
                .andExpect(content().string(containsString("tender.pdf")))
                .andExpect(content().string(containsString("پاسخ ناقص است")))
                // Opening the whole conversation needs the separate audit permission.
                .andExpect(content().string(not(containsString("/admin/chats?sessionId"))));
        mvc.perform(get("/admin/feedback").param("botId", "999999").with(reviewer))
                .andExpect(content().string(not(containsString("سپرده چقدر است؟"))));

        mvc.perform(post("/admin/feedback/" + id + "/review").param("reviewed", "true").param("note", "صفحه ۲")
                        .with(reviewer).with(csrf()))
                .andExpect(status().is3xxRedirection()).andExpect(flash().attributeExists("success"));
        assertThat(feedback.findById(id).orElseThrow().getReviewedBy()).isEqualTo("reviewer");
        mvc.perform(get("/admin/feedback").with(reviewer))
                .andExpect(content().string(not(containsString("سپرده چقدر است؟"))));
        mvc.perform(get("/admin/feedback").param("state", "reviewed").with(reviewer))
                .andExpect(content().string(containsString("سپرده چقدر است؟")));

        rate(owner, reply.getId(), "{\"helpful\":false,\"reason\":\"OUTDATED\"}", 200);
        assertThat(feedback.findById(id).orElseThrow().isReviewed()).isFalse();

        // A conversation that its owner deleted is visible only in the archive of the full administrator.
        session.setArchivedAt(LocalDateTime.now());
        sessions.save(session);
        mvc.perform(get("/admin/feedback").with(reviewer)).andExpect(status().isOk())
                .andExpect(content().string(not(containsString("سپرده چقدر است؟"))));
        assertThat(feedback.countByHelpfulAndSessionArchivedAtIsNull(false)).isZero();
    }

    @Test
    void regularUserCannotOpenTheReviewPage() throws Exception {
        mvc.perform(get("/admin/feedback").with(as(owner))).andExpect(status().isForbidden());
        mvc.perform(post("/admin/feedback/1/review").param("reviewed", "true").with(as(owner)).with(csrf()))
                .andExpect(status().isForbidden());
    }

    @Test
    void ratingSurvivesRegenerationButNotConversationDeletion() throws Exception {
        rate(owner, reply.getId(), "{\"helpful\":false}", 200);
        owner.setRoles(new HashSet<>(Set.of(roles.findByName("ROLE_DEPT_ADMIN").orElseThrow())));
        users.save(owner);
        var turn = chatService.prepareStreamingTurn(owner, bot.getId(), session.getId(), "سپرده چقدر است؟", true);
        // The earlier reply stays until a new one exists, and it is not part of the history sent to the model.
        assertThat(messages.existsById(reply.getId())).isTrue();
        assertThat(turn.history()).noneMatch(m -> reply.getId().equals(m.getId()));
        assertThat(turn.replacedMessageId()).isEqualTo(reply.getId());
        int before = messages.findById(reply.getId()).orElseThrow().getInputTokens() == null ? 0
                : messages.findById(reply.getId()).orElseThrow().getInputTokens();
        chatService.recordUnansweredReading(turn, owner, 300);
        assertThat(messages.findById(reply.getId()).orElseThrow().getInputTokens()).isEqualTo(before + 100);
        long used = messages.sumUserConsumedTokensSince(owner, java.time.LocalDateTime.now().minusHours(1));
        chatService.finalizeStreamingTurn(turn, owner, "پاسخ تازه", List.of(), 10, List.of());
        assertThat(messages.sumUserConsumedTokensSince(owner, java.time.LocalDateTime.now().minusHours(1))).isGreaterThan(used);

        assertThat(messages.existsById(reply.getId())).isFalse();
        MessageFeedback row = feedback.findAll().getFirst();
        assertThat(row.getMessageId()).isNull();
        assertThat(row.getAnswer()).contains("۵");

        chatService.deleteSession(session.getId(), owner);
        // With archive retention enabled (default 30 days), the session is archived first and purged permanently below.
        chatService.permanentlyDeleteArchivedSession(session.getId(), "admin");
        assertThat(feedback.count()).isZero();
    }

    private void rate(User who, Long messageId, String body, int expected) throws Exception {
        mvc.perform(put(path(messageId)).contentType(MediaType.APPLICATION_JSON).content(body).with(as(who)).with(csrf()))
                .andExpect(status().is(expected));
    }

    private static String path(Long messageId) {
        return "/api/chat/message/" + messageId + "/feedback";
    }

    private static RequestPostProcessor as(User who) {
        return user(who.getUsername()).roles("USER");
    }

    private User account(String name, Role role, Department department) {
        User account = new User();
        account.setUsername(name);
        account.setPassword("hash");
        account.setFullName(name);
        account.setRoles(new HashSet<>(Set.of(role)));
        account.setDepartments(new HashSet<>(Set.of(department)));
        return users.save(account);
    }

    private ChatMessage message(ChatMessage.Role role, String text, int minutesAgo) {
        ChatMessage row = new ChatMessage();
        row.setSession(session);
        row.setRole(role);
        row.setContent(text);
        row.setCreatedAt(LocalDateTime.now().minusMinutes(minutesAgo));
        if (role == ChatMessage.Role.ASSISTANT) {
            row.setRagSources(RagCitationDto.toJson(List.of(new RagCitationDto("tender.pdf", "صفحه ۲", "متن", 1L))));
        }
        return messages.save(row);
    }
}
