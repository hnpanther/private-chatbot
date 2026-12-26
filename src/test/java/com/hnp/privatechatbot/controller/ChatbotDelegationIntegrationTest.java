package com.hnp.privatechatbot.controller;

import com.hnp.privatechatbot.dto.UserCreateRequest;
import com.hnp.privatechatbot.entity.*;
import com.hnp.privatechatbot.repository.ChatSessionRepository;
import com.hnp.privatechatbot.repository.KnowledgeDocumentRepository;
import com.hnp.privatechatbot.service.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * End-to-end integration test verifying per-chatbot delegated group ownership ({@link ChatbotRoleGrant}):
 * <ul>
 *   <li>Administrator creates two chatbots ("Tender Bot" and "HR Bot") and delegates "Tender Bot"
 *       (RAG documents + safe operational settings + conversation audit) to a custom group ("Tender Managers").</li>
 *   <li>A member of "Tender Managers" can upload/assign RAG files to "Tender Bot", edit "Tender Bot"'s
 *       system prompt &amp; toggles (without altering its LLM endpoint/provider or deleting the bot),
 *       and inspect user conversations on "Tender Bot" while strictly blocked from "HR Bot".</li>
 *   <li>Cloning the group copies its per-chatbot grants cleanly.</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
class ChatbotDelegationIntegrationTest {

    @Autowired WebApplicationContext wac;
    @Autowired AdminService adminService;
    @Autowired RoleService roleService;
    @Autowired UserService userService;
    @Autowired ChatService chatService;
    @Autowired ChatbotDelegationService delegationService;
    @Autowired KnowledgeDocumentService documentService;
    @Autowired KnowledgeDocumentRepository documentRepository;
    @Autowired ChatSessionRepository sessionRepository;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(wac)
                .apply(SecurityMockMvcConfigurers.springSecurity())
                .build();
        documentService.setAsyncSubmissionEnabled(false);
    }

    @Test
    void delegatedGroup_managesRagSettingsAndChatsOnlyForAssignedChatbot_andClonesCleanly() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 6);

        // 1. Admin creates two departments and two chatbots: Tender Bot & HR Bot
        Department tenderDept = new Department();
        tenderDept.setName("مناقصات-" + suffix);
        tenderDept = adminService.saveDepartment(tenderDept);

        Department hrDept = new Department();
        hrDept.setName("منابع انسانی-" + suffix);
        hrDept = adminService.saveDepartment(hrDept);

        ChatBot tenderBot = new ChatBot();
        tenderBot.setName("چت‌بات مناقصات " + suffix);
        tenderBot.setDepartment(tenderDept);
        tenderBot.setLlmProvider(ChatBot.LlmProvider.OPENAI_COMPATIBLE);
        tenderBot.setLlmBaseUrl("http://internal-vllm:8000/v1");
        tenderBot.setLlmApiKey("secret-infra-key");
        tenderBot.setLlmModel("Qwen/Qwen3-4B-AWQ");
        tenderBot = adminService.saveChatBot(tenderBot);

        ChatBot hrBot = new ChatBot();
        hrBot.setName("چت‌بات منابع انسانی " + suffix);
        hrBot.setDepartment(hrDept);
        hrBot = adminService.saveChatBot(hrBot);

        // 2. Admin creates custom group "Tender Managers" via POST /admin/roles/save with per-chatbot grants on tenderBot ONLY
        mockMvc.perform(post("/admin/roles/save")
                        .with(user("admin").roles("ADMIN"))
                        .with(csrf())
                        .param("displayName", "گروه مدیریت مناقصات " + suffix)
                        .param("customCode", "TENDER_MGR_" + suffix)
                        .param("permissions", "CHAT_USE", "CHAT_VIEW_CITATIONS")
                        .param("grantRagBotIds", String.valueOf(tenderBot.getId()))
                        .param("grantSettingsBotIds", String.valueOf(tenderBot.getId()))
                        .param("grantAuditBotIds", String.valueOf(tenderBot.getId())))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/admin/roles"));

        Role tenderRole = roleService.findAll().stream()
                .filter(r -> r.getName().contains("TENDER_MGR_" + suffix.toUpperCase()))
                .findFirst()
                .orElseThrow();

        // 3. Create user in Tender Managers group (with NO department membership)
        UserCreateRequest ureq = new UserCreateRequest();
        ureq.setUsername("tender_mgr_" + suffix);
        ureq.setPassword("Pass1234!");
        ureq.setFullName("مدیر چت‌بات مناقصات");
        ureq.setRoleIds(Set.of(tenderRole.getId()));
        User mgrUser = userService.createUser(ureq);

        UserDetails principal = userService.createUserDetailsFromUser(mgrUser.getUsername());
        assertThat(principal.getAuthorities().stream().map(Object::toString).toList())
                .contains(
                        ChatbotDelegationService.AUTHORITY_BOT_MANAGE_RAG,
                        ChatbotDelegationService.AUTHORITY_BOT_EDIT_SETTINGS,
                        ChatbotDelegationService.AUTHORITY_BOT_AUDIT_CHATS);

        // Delegated manager automatically sees Tender Bot (and NOT HR Bot) in /chat
        assertThat(chatService.getAccessibleChatBots(mgrUser))
                .extracting(ChatBot::getId)
                .contains(tenderBot.getId())
                .doesNotContain(hrBot.getId());

        // 4. RAG Document Management: allowed on Tender Bot, blocked (403) on HR Bot
        MockMultipartFile tenderFile = new MockMultipartFile(
                "files", "tender-spec.txt", "text/plain", "شرایط مناقصه ۱۲۳".getBytes(StandardCharsets.UTF_8));
        mockMvc.perform(multipart("/admin/documents/upload")
                        .file(tenderFile)
                        .param("globalScope", "false")
                        .param("chatbotIds", String.valueOf(tenderBot.getId()))
                        .with(user(principal))
                        .with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/admin/documents"))
                .andExpect(flash().attributeExists("success"));

        MockMultipartFile illegalHrFile = new MockMultipartFile(
                "files", "hr-secret.txt", "text/plain", "محرمانه منابع انسانی".getBytes(StandardCharsets.UTF_8));
        mockMvc.perform(multipart("/admin/documents/upload")
                        .file(illegalHrFile)
                        .param("globalScope", "false")
                        .param("chatbotIds", String.valueOf(hrBot.getId()))
                        .with(user(principal))
                        .with(csrf()))
                .andExpect(status().isForbidden());

        List<KnowledgeDocument> visibleDocs = documentService.listDocumentsForUser(mgrUser, false);
        assertThat(visibleDocs).extracting(KnowledgeDocument::getOriginalFilename).contains("tender-spec.txt");

        // Delegated RAG manager can also delete documents owned exclusively by their managed chatbot
        KnowledgeDocument uploadedDoc = visibleDocs.stream()
                .filter(d -> "tender-spec.txt".equals(d.getOriginalFilename()))
                .findFirst()
                .orElseThrow();
        mockMvc.perform(post("/admin/documents/" + uploadedDoc.getId() + "/delete")
                        .with(user(principal))
                        .with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/admin/documents"))
                .andExpect(flash().attributeExists("success"));
        assertThat(documentRepository.findById(uploadedDoc.getId())).isEmpty();

        // 5. Safe Chatbot Settings: can update systemPrompt & description, CANNOT hijack LLM URL/model or delete bot
        mockMvc.perform(post("/admin/chatbots/save")
                        .with(user(principal))
                        .with(csrf())
                        .param("id", String.valueOf(tenderBot.getId()))
                        .param("name", "نام هک‌شده")
                        .param("departmentId", String.valueOf(hrDept.getId()))
                        .param("description", "دستیار تخصصی اسناد مناقصات")
                        .param("systemPrompt", "فقط بر اساس اسناد مناقصه پاسخ بده.")
                        .param("llmProvider", "OPENAI_COMPATIBLE")
                        .param("llmBaseUrl", "http://attacker.evil:9000/v1")
                        .param("llmModel", "evil-model")
                        .param("ragEnabled", "true")
                        .param("documentsOnly", "true")
                        .param("noAnswerMessage", "متن مدیر واحد")
                        .param("thinkingEnabled", "false")
                        .param("chartsEnabled", "true")
                        .param("tablesEnabled", "true")
                        .param("diagramsEnabled", "true")
                        .param("active", "true"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/admin/chatbots"));

        ChatBot reloadedBot = adminService.getChatBotById(tenderBot.getId()).orElseThrow();
        assertThat(reloadedBot.getDescription()).isEqualTo("دستیار تخصصی اسناد مناقصات");
        assertThat(reloadedBot.getSystemPrompt()).isEqualTo("فقط بر اساس اسناد مناقصه پاسخ بده.");
        assertThat(reloadedBot.isThinkingEnabled()).isFalse();
        // The answer policy belongs to the full administrator.
        assertThat(reloadedBot.isDocumentsOnly()).isFalse();
        assertThat(reloadedBot.getNoAnswerMessage()).isNull();
        // Infrastructure & ownership fields MUST remain untouched!
        assertThat(reloadedBot.getName()).isEqualTo("چت‌بات مناقصات " + suffix);
        assertThat(reloadedBot.getDepartment().getId()).isEqualTo(tenderDept.getId());
        assertThat(reloadedBot.getLlmBaseUrl()).isEqualTo("http://internal-vllm:8000/v1");
        assertThat(reloadedBot.getLlmModel()).isEqualTo("Qwen/Qwen3-4B-AWQ");

        // Deleting the chatbot or creating a new chatbot is strictly forbidden (403)
        mockMvc.perform(post("/admin/chatbots/" + tenderBot.getId() + "/delete")
                        .with(user(principal))
                        .with(csrf()))
                .andExpect(status().isForbidden());

        mockMvc.perform(post("/admin/chatbots/save")
                        .with(user(principal))
                        .with(csrf())
                        .param("name", "چت‌بات غیرمجاز")
                        .param("departmentId", String.valueOf(tenderDept.getId())))
                .andExpect(status().isForbidden());

        // 6. Scoped Chat Audit: sees sessions on Tender Bot, blocked (403) from inspecting HR Bot session
        ChatSession tenderSession = new ChatSession();
        tenderSession.setUser(mgrUser);
        tenderSession.setChatBot(tenderBot);
        tenderSession.setTitle("سوال درباره تضمین مناقصه");
        tenderSession = sessionRepository.save(tenderSession);

        ChatSession hrSession = new ChatSession();
        hrSession.setUser(mgrUser);
        hrSession.setChatBot(hrBot);
        hrSession.setTitle("سوال محرمانه فیش حقوقی");
        hrSession = sessionRepository.save(hrSession);

        String auditHtml = mockMvc.perform(get("/admin/chats")
                        .param("sessionId", String.valueOf(tenderSession.getId()))
                        .with(user(principal)))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString(StandardCharsets.UTF_8);

        assertThat(auditHtml)
                .contains("سوال درباره تضمین مناقصه")
                .doesNotContain("سوال محرمانه فیش حقوقی");

        mockMvc.perform(get("/admin/chats")
                        .param("sessionId", String.valueOf(hrSession.getId()))
                        .with(user(principal)))
                .andExpect(status().isForbidden());

        // 7. Cloning the group also clones its per-chatbot grants
        final Long expectedTenderBotId = tenderBot.getId();
        Role cloned = roleService.cloneRole(tenderRole.getId(), "کپی مدیر مناقصات", "TENDER_COPY_" + suffix, "");
        assertThat(delegationService.grantsByRole().get(cloned.getId()))
                .hasSize(1)
                .first()
                .satisfies(g -> {
                    assertThat(g.getChatBot().getId()).isEqualTo(expectedTenderBotId);
                    assertThat(g.isCanManageRag()).isTrue();
                    assertThat(g.isCanEditSettings()).isTrue();
                    assertThat(g.isCanAuditChats()).isTrue();
                });
    }
}
