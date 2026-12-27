package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.dto.DocumentLimit;
import com.hnp.privatechatbot.dto.RagCitationDto;
import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.entity.ChatMessage;
import com.hnp.privatechatbot.entity.ChatSession;
import com.hnp.privatechatbot.entity.Department;
import com.hnp.privatechatbot.entity.KnowledgeDocument;
import com.hnp.privatechatbot.entity.Permission;
import com.hnp.privatechatbot.entity.Role;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.repository.ChatBotRepository;
import com.hnp.privatechatbot.repository.ChatMessageRepository;
import com.hnp.privatechatbot.repository.ChatSessionRepository;
import com.hnp.privatechatbot.repository.DepartmentRepository;
import com.hnp.privatechatbot.repository.KnowledgeDocumentRepository;
import com.hnp.privatechatbot.repository.RoleRepository;
import com.hnp.privatechatbot.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.WebApplicationContext;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * Verifies the dual-role enterprise scenario where a user (e.g. {@code m.moosapoor}) is a
 * Department Manager ({@code ROLE_DEPT_ADMIN}) of Department A (Tenders) AND simultaneously
 * a regular user of another department's chatbot B (IT / HR):
 * <ul>
 *   <li>Full manager capabilities on Chatbot A (citations, thinking toggle, attachments, advanced tools,
 *       unrestricted RAG docs, document/member/request/ticket/toggle administration).</li>
 *   <li>Strictly regular-user ({@code ROLE_USER}) capabilities on Chatbot B (can chat, give feedback,
 *       and open user tickets; NO RAG citations, NO thinking toggle, NO private uploads, NO advanced tools;
 *       document ACL limits enforced; ZERO admin access to Chatbot B's settings, toggle, docs, members, or staff tickets).</li>
 * </ul>
 */
@SpringBootTest
@Transactional
@TestPropertySource(properties = {
        "app.registration.enabled=true"
})
class DeptManagerAsRegularUserTest {

    @Autowired private WebApplicationContext context;
    @Autowired private DepartmentRepository departmentRepository;
    @Autowired private ChatBotRepository chatBotRepository;
    @Autowired private RoleRepository roleRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private KnowledgeDocumentRepository documentRepository;
    @Autowired private ChatSessionRepository sessionRepository;
    @Autowired private ChatMessageRepository messageRepository;
    @Autowired private ChatbotAccessService accessService;
    @Autowired private ChatAttachmentPolicyService attachmentPolicyService;
    @Autowired private ChatService chatService;
    @Autowired private KnowledgeDocumentService documentService;
    @Autowired private SupportTicketService ticketService;
    @Autowired private AccessRequestService accessRequestService;

    private MockMvc mvc() {
        return MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
    }

    private Department saveDept(String name) {
        Department d = new Department();
        d.setName(name);
        d.setActive(true);
        return departmentRepository.saveAndFlush(d);
    }

    private ChatBot saveBot(Department dept, String name) {
        ChatBot b = new ChatBot();
        b.setName(name);
        b.setDepartment(dept);
        b.setActive(true);
        b.setRagEnabled(true);
        b.setThinkingEnabled(true);
        b.setRegistrationOpen(true);
        return chatBotRepository.saveAndFlush(b);
    }

    private User saveUser(String username, Role role, Department dept) {
        User u = new User();
        u.setUsername(username);
        u.setPassword("{noop}secret");
        u.setFullName(username);
        u.setEnabled(true);
        u.setRoles(Set.of(role));
        u.setDepartments(Set.of(dept));
        return userRepository.saveAndFlush(u);
    }

    private KnowledgeDocument saveDoc(ChatBot bot, String filename, boolean restricted) {
        KnowledgeDocument d = new KnowledgeDocument();
        d.setOriginalFilename(filename);
        d.setStoredPath("documents/" + UUID.randomUUID() + "/" + filename);
        d.setFileSize(128L);
        d.setContentType("text/plain");
        d.setGlobalScope(false);
        d.setEnabled(true);
        d.setRestrictedAudience(restricted);
        d.setStatus(KnowledgeDocument.Status.INDEXED);
        d.setAssignedChatBots(new java.util.HashSet<>(Set.of(bot)));
        return documentRepository.saveAndFlush(d);
    }

    private static SecurityMockMvcRequestPostProcessors.UserRequestPostProcessor asDeptManager(User u) {
        List<String> authorities = new java.util.ArrayList<>();
        authorities.add("ROLE_DEPT_ADMIN");
        for (Permission p : com.hnp.privatechatbot.entity.FixedRole.ROLE_DEPT_ADMIN.getPermissions()) {
            authorities.add("PERM_" + p.name());
        }
        return user(u.getUsername()).authorities(authorities.stream()
                .map(org.springframework.security.core.authority.SimpleGrantedAuthority::new).toList());
    }

    @Test
    void departmentManagerOfTendersActsStrictlyAsRegularUserOnOtherChatbots() throws Exception {
        Department tendersDept = saveDept("واحد مناقصات تست");
        Department itDept = saveDept("واحد فناوری تست");
        ChatBot tendersBot = saveBot(tendersDept, "چت‌بات مناقصات");
        ChatBot itBot = saveBot(itDept, "چت‌بات پشتیبانی IT");

        Role adminRole = roleRepository.findByName("ROLE_ADMIN").orElseThrow();
        Role deptAdminRole = roleRepository.findByName("ROLE_DEPT_ADMIN").orElseThrow();
        User rootAdmin = saveUser("root_dual_admin", adminRole, itDept);
        User moosapoor = saveUser("m.moosapoor", deptAdminRole, tendersDept);
        User itManager = saveUser("it_dual_mgr", deptAdminRole, itDept);

        KnowledgeDocument tendersDoc = saveDoc(tendersBot, "tender-spec.pdf", false);
        KnowledgeDocument itPublicDoc = saveDoc(itBot, "it-handbook.pdf", false);
        KnowledgeDocument itSecretDoc = saveDoc(itBot, "it-secret-passwords.pdf", true);

        // Grant m.moosapoor regular access to IT Bot (limited strictly to itPublicDoc).
        accessService.grant(rootAdmin, itBot.getId(), moosapoor,
                new DocumentLimit(false, List.of(), List.of(itPublicDoc.getId())));
        // Also grant Tenders department further-department use on IT Bot to verify NO management escalation!
        accessService.saveDepartmentAccess(rootAdmin, itBot.getId(), tendersDept.getId(),
                new DocumentLimit(true, List.of(), List.of()));

        // 1. Both chatbots are accessible in the chat workspace.
        assertThat(chatService.getAccessibleChatBots(moosapoor))
                .extracting(ChatBot::getId)
                .containsExactlyInAnyOrder(tendersBot.getId(), itBot.getId());

        // 2. Manager vs regular-user capability boundaries per chatbot.
        assertThat(accessService.isManagerOf(moosapoor, tendersBot)).isTrue();
        assertThat(accessService.isManagerOf(moosapoor, itBot)).isFalse();

        // On Tenders Bot (managed): full ROLE_DEPT_ADMIN chat rights + attachment uploads + unrestricted docs.
        assertThat(accessService.hasPermissionForChatBot(moosapoor, tendersBot, Permission.CHAT_VIEW_CITATIONS)).isTrue();
        assertThat(accessService.hasPermissionForChatBot(moosapoor, tendersBot, Permission.CHAT_THINKING_TOGGLE)).isTrue();
        assertThat(accessService.hasPermissionForChatBot(moosapoor, tendersBot, Permission.CHAT_ADVANCED_TOOLS)).isTrue();
        assertThat(attachmentPolicyService.resolveForChatBot(moosapoor, tendersBot).canUpload()).isTrue();
        assertThat(accessService.allowedDocuments(moosapoor, tendersBot)).isNull();

        // On IT Bot (regular user): strictly ROLE_USER chat rights + NO uploads + document ACL enforced!
        assertThat(accessService.hasPermissionForChatBot(moosapoor, itBot, Permission.CHAT_USE)).isTrue();
        assertThat(accessService.hasPermissionForChatBot(moosapoor, itBot, Permission.CHAT_FEEDBACK)).isTrue();
        assertThat(accessService.hasPermissionForChatBot(moosapoor, itBot, Permission.TICKET_USE)).isTrue();
        assertThat(accessService.hasPermissionForChatBot(moosapoor, itBot, Permission.CHAT_VIEW_CITATIONS)).isFalse();
        assertThat(accessService.hasPermissionForChatBot(moosapoor, itBot, Permission.CHAT_THINKING_TOGGLE)).isFalse();
        assertThat(accessService.hasPermissionForChatBot(moosapoor, itBot, Permission.CHAT_ADVANCED_TOOLS)).isFalse();
        assertThat(accessService.hasPermissionForChatBot(moosapoor, itBot, Permission.CHAT_COPY_REPLY)).isFalse();
        assertThat(attachmentPolicyService.resolveForChatBot(moosapoor, itBot).canUpload()).isFalse();
        assertThat(accessService.allowedDocuments(moosapoor, itBot))
                .containsExactly(itPublicDoc.getId())
                .doesNotContain(itSecretDoc.getId());

        // 3. Citations are visible on Tenders Bot session, but hidden on IT Bot session (same user!).
        ChatSession tendersSession = chatService.createSession(moosapoor, tendersBot.getId());
        ChatSession itSession = chatService.createSession(moosapoor, itBot.getId());

        ChatMessage tendersReply = new ChatMessage();
        tendersReply.setSession(tendersSession);
        tendersReply.setRole(ChatMessage.Role.ASSISTANT);
        tendersReply.setContent("پاسخ مناقصه");
        tendersReply.setRagSources(RagCitationDto.toJson(List.of(
                new RagCitationDto("tender-spec.pdf", "صفحه ۱", "متن", tendersDoc.getId()))));
        messageRepository.save(tendersReply);

        ChatMessage itReply = new ChatMessage();
        itReply.setSession(itSession);
        itReply.setRole(ChatMessage.Role.ASSISTANT);
        itReply.setContent("پاسخ پشتیبانی");
        itReply.setRagSources(RagCitationDto.toJson(List.of(
                new RagCitationDto("it-handbook.pdf", "صفحه ۲", "متن", itPublicDoc.getId()))));
        messageRepository.save(itReply);

        // Chat UI renders manager capabilities on Tenders Bot and regular-user view on IT Bot.
        mvc().perform(get("/chat/" + tendersBot.getId()).param("sessionId", String.valueOf(tendersSession.getId()))
                        .with(asDeptManager(moosapoor)))
                .andExpect(status().isOk())
                .andExpect(model().attribute("canViewCitations", true))
                .andExpect(model().attribute("canToggleThinking", true))
                .andExpect(model().attribute("canUseAdvancedTools", true))
                .andExpect(model().attribute("canAttachFile", true))
                .andExpect(content().string(containsString("tender-spec.pdf")));

        mvc().perform(get("/chat/" + itBot.getId()).param("sessionId", String.valueOf(itSession.getId()))
                        .with(asDeptManager(moosapoor)))
                .andExpect(status().isOk())
                .andExpect(model().attribute("canViewCitations", false))
                .andExpect(model().attribute("canToggleThinking", false))
                .andExpect(model().attribute("canUseAdvancedTools", false))
                .andExpect(model().attribute("canAttachFile", false))
                .andExpect(content().string(not(containsString("it-handbook.pdf"))));

        // 4. Advanced session tools (rename / pin) and private file uploads succeed on Tenders Bot, denied on IT Bot.
        assertThat(chatService.renameSession(tendersSession.getId(), moosapoor, "مناقصه جدید").getTitle())
                .isEqualTo("مناقصه جدید");
        assertThatThrownBy(() -> chatService.renameSession(itSession.getId(), moosapoor, "تلاش غیرمجاز"))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> chatService.togglePinSession(itSession.getId(), moosapoor))
                .isInstanceOf(SecurityException.class);

        MockMultipartFile txt = new MockMultipartFile("file", "note.txt", "text/plain",
                "hello".getBytes(StandardCharsets.UTF_8));
        mvc().perform(multipart("/api/chat/attachments").file(txt)
                        .param("chatbotId", String.valueOf(itBot.getId()))
                        .param("draftKey", UUID.randomUUID().toString())
                        .with(asDeptManager(moosapoor)).with(csrf()))
                .andExpect(status().isForbidden());

        // 5. Admin boundaries: m.moosapoor manages ONLY Tenders Bot — NEVER IT Bot (even via further-department link!).
        mvc().perform(get("/admin/chatbots").with(asDeptManager(moosapoor)))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("چت‌بات مناقصات")))
                .andExpect(content().string(not(containsString("چت‌بات پشتیبانی IT"))));

        mvc().perform(post("/admin/chatbots/" + itBot.getId() + "/toggle").with(asDeptManager(moosapoor)).with(csrf()))
                .andExpect(status().isForbidden());

        assertThat(documentService.listDocumentsForUser(moosapoor, false))
                .extracting(KnowledgeDocument::getId)
                .contains(tendersDoc.getId())
                .doesNotContain(itPublicDoc.getId(), itSecretDoc.getId());

        assertThat(accessService.reviewableChatBots(moosapoor))
                .extracting(ChatBot::getId)
                .containsExactly(tendersBot.getId());

        // 6. Ticketing: m.moosapoor can submit a user ticket for IT Bot, which IT Manager sees (and m.moosapoor cannot manage).
        long ticketId = ticketService.createTicket(moosapoor, itBot.getId(),
                "مشکل در دسترسی به راهنمای IT", "GENERAL", "NORMAL",
                "سلام، به عنوان کاربر عادی این چت‌بات سوال دارم.");
        assertThat(ticketService.listUserTickets(moosapoor, null, "", 0).rows())
                .anyMatch(t -> t.id() == ticketId);
        assertThat(ticketService.listAdminTickets(itManager, null, null, "", 0).rows())
                .anyMatch(t -> t.id() == ticketId);
        assertThatThrownBy(() -> ticketService.getAdminTicket(moosapoor, ticketId))
                .isInstanceOf(SecurityException.class);

        // 7. Self-service request flow: m.moosapoor can request access to a third chatbot without losing ROLE_DEPT_ADMIN.
        Department hrDept = saveDept("واحد منابع انسانی تست");
        ChatBot hrBot = saveBot(hrDept, "چت‌بات منابع انسانی");
        accessRequestService.submit(moosapoor, hrBot.getId(), "نیاز به پرس‌وجو درباره قوانین مرخصی و امور اداری دارم.");
        var pendingReq = accessRequestService.requests(List.of(hrBot), "PENDING", "", 0).rows().getFirst();
        accessRequestService.approve(rootAdmin, pendingReq.id(), new DocumentLimit(true, List.of(), List.of()), "تایید شد");

        assertThat(chatService.getAccessibleChatBots(moosapoor))
                .extracting(ChatBot::getId)
                .contains(tendersBot.getId(), itBot.getId(), hrBot.getId());
        assertThat(accessService.isManagerOf(moosapoor, hrBot)).isFalse();
        assertThat(accessService.hasPermissionForChatBot(moosapoor, hrBot, Permission.CHAT_VIEW_CITATIONS)).isFalse();
        assertThat(accessService.isManagerOf(moosapoor, tendersBot)).isTrue();
    }
}
