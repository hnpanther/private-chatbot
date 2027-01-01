package com.hnp.privatechatbot.controller;

import com.hnp.privatechatbot.config.DataInitializer;
import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.entity.ChatMessage;
import com.hnp.privatechatbot.entity.ChatSession;
import com.hnp.privatechatbot.entity.Department;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.entity.Role;
import com.hnp.privatechatbot.dto.RagCitationDto;
import com.hnp.privatechatbot.repository.ChatSessionRepository;
import com.hnp.privatechatbot.repository.ChatMessageRepository;
import com.hnp.privatechatbot.service.ChatService;
import com.hnp.privatechatbot.service.LlmService;
import com.hnp.privatechatbot.service.UserService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.util.List;
import java.util.Set;
import java.util.Optional;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;

import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * Integration tests for {@link AuthController}, {@link ChatController}, and offline static/WebJar asset serving.
 * Ensures all Thymeleaf views render without template errors and bundled offline assets return HTTP 200.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
class ChatAndAuthControllerTest {

    @Autowired
    WebApplicationContext wac;

    @MockitoBean
    ChatService chatService;

    @MockitoBean
    UserService userService;

    @MockitoBean
    LlmService llmService;

    @MockitoBean
    DataInitializer dataInitializer;

    @MockitoBean ChatSessionRepository sessions;
    @MockitoBean ChatMessageRepository messages;

    MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(wac)
                .apply(SecurityMockMvcConfigurers.springSecurity())
                .build();
    }

    @Test
    void loginPage_rendersWithErrorAndLogoutAlerts() throws Exception {
        mockMvc.perform(get("/login").param("error", "true").param("logout", "true"))
                .andExpect(status().isOk())
                .andExpect(view().name("auth/login"))
                .andExpect(model().attributeExists("errorMsg", "logoutMsg", "brandTitle", "brandSubtitle"));
    }

    @Test
    void offlineAssetsAndWebJars_areServedLocallyWithoutAuth() throws Exception {
        mockMvc.perform(get("/webjars/bootstrap/5.3.9/dist/css/bootstrap.rtl.min.css"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/webjars/bootstrap-icons/1.13.2/font/bootstrap-icons.css"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/webjars/bootstrap/5.3.9/dist/js/bootstrap.bundle.min.js"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/fonts/vazirmatn/Vazirmatn-Variable.woff2"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/css/style.css"))
                .andExpect(status().isOk());
        for (String asset : List.of("/js/rich-reply.js", "/css/rich-reply.css",
                "/js/vendor/echarts/echarts.min.js", "/js/vendor/mermaid/mermaid.min.js",
                "/js/vendor/tabulator-tables/tabulator.min.js", "/js/vendor/tabulator-tables/tabulator.min.css")) {
            mockMvc.perform(get(asset)).andExpect(status().isOk());
        }
        mockMvc.perform(get("/js/app.js"))
                .andExpect(status().isOk());
    }

    @Test
    @WithMockUser(username = "alice")
    void chatHome_authenticated_rendersChatIndexView() throws Exception {
        User alice = new User();
        alice.setId(1L);
        alice.setUsername("alice");

        Department hr = new Department();
        hr.setId(10L);
        hr.setName("HR");
        alice.setDepartments(Set.of(hr));

        ChatBot bot = new ChatBot();
        bot.setId(5L);
        bot.setName("HR Assistant");
        bot.setDepartment(hr);

        when(userService.findByUsername("alice")).thenReturn(alice);
        when(chatService.getAccessibleChatBots(alice)).thenReturn(List.of(bot));

        mockMvc.perform(get("/chat"))
                .andExpect(status().isOk())
                .andExpect(view().name("chat/index"))
                .andExpect(model().attributeExists("chatBots", "currentUser"));
    }

    @Test
    @WithMockUser(username = "alice")
    void chatWithBotAndSession_authenticated_rendersMessagesAndSidebar() throws Exception {
        User alice = new User();
        alice.setId(1L);
        alice.setUsername("alice");

        Department hr = new Department();
        hr.setId(10L);
        hr.setName("HR");
        alice.setDepartments(Set.of(hr));

        ChatBot bot = new ChatBot();
        bot.setId(5L);
        bot.setName("HR Assistant");
        bot.setDescription("Answers HR policy questions");
        bot.setDepartment(hr);

        ChatSession session = new ChatSession();
        session.setId(42L);
        session.setTitle("Leave policy");
        session.setUser(alice);
        session.setChatBot(bot);

        ChatMessage userMsg = new ChatMessage();
        userMsg.setId(100L);
        userMsg.setRole(ChatMessage.Role.USER);
        userMsg.setContent("How many leave days?");
        userMsg.setSession(session);

        ChatMessage aiMsg = new ChatMessage();
        aiMsg.setId(101L);
        aiMsg.setRole(ChatMessage.Role.ASSISTANT);
        aiMsg.setContent("""
                **26 days** per year.
                ```chart
                {"chartType":"bar","title":"تعداد درخواست‌ها","categories":["فروردین","اردیبهشت","خرداد"],"series":[{"name":"مرخصی","data":[12,15,20]}]}
                ```
                ```table
                {"title":"درخواست‌های ثبت‌شده","columns":["ماه","تعداد"],"rows":[["فروردین",12],["اردیبهشت",15],["خرداد",20]]}
                ```
                ```mermaid
                flowchart TD
                    A["ثبت درخواست"] --> B["بررسی مدیر"]
                    B --> C["اعلام نتیجه"]
                ```
                """);
        var parser = new com.hnp.privatechatbot.service.RichReply(bot);
        parser.feed(aiMsg.getContent());
        var blocks = parser.finish();
        org.assertj.core.api.Assertions.assertThat(blocks).hasSize(3);
        aiMsg.setRichBlocks(com.hnp.privatechatbot.service.RichReply.serialize(blocks));
        aiMsg.setContent("<thought>private-token</thought>" + aiMsg.getContent());
        aiMsg.setSession(session);
        aiMsg.setRagSources(RagCitationDto.toJson(List.of(new RagCitationDto(
                "leave.pdf", "page", "policy", 1L, Set.of(RagCitationDto.Method.KEYWORD, RagCitationDto.Method.SEMANTIC), 0.875))));

        when(userService.findByUsername("alice")).thenReturn(alice);
        when(chatService.getAccessibleChatBots(alice)).thenReturn(List.of(bot));
        when(chatService.getUserSessions(alice, bot)).thenReturn(List.of(session));
        when(chatService.getSession(42L, alice)).thenReturn(session);
        when(chatService.getSessionMessages(session)).thenReturn(List.of(userMsg, aiMsg));
        when(chatService.presentCitationsWithResolvedPermission(any(), any(), org.mockito.ArgumentMatchers.anyBoolean())).thenAnswer(invocation ->
                Boolean.TRUE.equals(invocation.getArgument(2))
                        ? ChatService.visibleCitations(invocation.getArgument(0), RagCitationDto.fromJson(invocation.getArgument(1)))
                        : List.of());

        mockMvc.perform(get("/chat/5").param("sessionId", "42"))
                .andExpect(status().isOk())
                .andExpect(view().name("chat/index"))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("data-blocks=")))
                .andExpect(model().attributeExists("selectedBot", "sessions", "activeSession", "messages"))
                .andExpect(content().string(not(containsString("leave.pdf"))));

        // Re-evaluate visibility on every reload, including after a role downgrade.
        alice.setRoles(Set.of(new Role("ROLE_ADMIN", "Admin")));
        mockMvc.perform(get("/chat/5").param("sessionId", "42"))
                .andExpect(content().string(not(containsString("private-token"))))
                .andExpect(content().string(containsString("&quot;semanticScore&quot;:0.875")))
                .andExpect(content().string(containsString("&quot;methods&quot;")));
        alice.setRoles(Set.of(new Role("ROLE_DEPT_ADMIN", "Manager")));
        mockMvc.perform(get("/chat/5").param("sessionId", "42"))
                .andExpect(content().string(containsString("leave.pdf")))
                .andExpect(content().string(not(containsString("&quot;semanticScore&quot;"))))
                .andExpect(content().string(not(containsString("&quot;methods&quot;"))));

        when(sessions.searchForAudit(any(), any(), any(), any())).thenReturn(org.springframework.data.domain.Page.empty());
        when(sessions.findForAuditById(42L)).thenReturn(Optional.of(session));
        when(messages.findBySessionOrderByCreatedAtAsc(session)).thenReturn(List.of(aiMsg));
        mockMvc.perform(get("/admin/chats").param("sessionId", "42").with(user("admin").roles("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("leave.pdf")))
                .andExpect(content().string(not(containsString("private-token"))))
                .andExpect(content().string(containsString("شباهت معنایی")))
                .andExpect(content().string(containsString("کلیدواژه")));
        mockMvc.perform(get("/admin/chats").param("sessionId", "42").with(user("auditor").authorities(
                        new org.springframework.security.core.authority.SimpleGrantedAuthority("PERM_ADMIN_AUDIT_CHATS"))))
                .andExpect(status().isOk())
                .andExpect(content().string(not(containsString("leave.pdf"))));
    }
}
