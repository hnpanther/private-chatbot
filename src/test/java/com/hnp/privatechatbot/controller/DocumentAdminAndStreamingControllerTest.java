package com.hnp.privatechatbot.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hnp.privatechatbot.config.DataInitializer;
import com.hnp.privatechatbot.dto.ChatRequest;
import com.hnp.privatechatbot.dto.RagCitationDto;
import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.entity.ChatMessage;
import com.hnp.privatechatbot.entity.ChatSession;
import com.hnp.privatechatbot.entity.Department;
import com.hnp.privatechatbot.entity.KnowledgeDocument;
import com.hnp.privatechatbot.entity.Role;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.service.AdminService;
import com.hnp.privatechatbot.service.ChatService;
import com.hnp.privatechatbot.service.KnowledgeDocumentService;
import com.hnp.privatechatbot.service.LlmService;
import com.hnp.privatechatbot.service.UserService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import reactor.core.publisher.Flux;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * Integration tests covering SSE token streaming, session workspace endpoints (pin, rename, search, export),
 * Knowledge Base document upload routes, and {@code ROLE_DEPT_ADMIN} authorization boundaries.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
class DocumentAdminAndStreamingControllerTest {

    @Autowired WebApplicationContext wac;

    @MockitoBean ChatService chatService;
    @MockitoBean UserService userService;
    @MockitoBean LlmService llmService;
    @MockitoBean AdminService adminService;
    @MockitoBean KnowledgeDocumentService documentService;
    @MockitoBean DataInitializer dataInitializer;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private MockMvc mockMvc;
    private User alice;
    private Department hrDept;
    private ChatBot hrBot;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(wac)
                .apply(SecurityMockMvcConfigurers.springSecurity())
                .build();

        hrDept = new Department();
        hrDept.setId(1L);
        hrDept.setName("HR");

        hrBot = new ChatBot();
        hrBot.setId(5L);
        hrBot.setName("HR Bot");
        hrBot.setDepartment(hrDept);

        alice = new User();
        alice.setId(2L);
        alice.setUsername("alice");
        alice.setDepartments(Set.of(hrDept));
        alice.setRoles(Set.of(new Role("ROLE_DEPT_ADMIN", "Department Manager")));
    }

    // ── SSE Token Streaming ───────────────────────────────────────────────────

    @Test
    @WithMockUser(username = "alice")
    void streamMessage_emitsMetaCitationsTokenAndDoneSseEvents() throws Exception {
        when(userService.findByUsername("alice")).thenReturn(alice);
        when(chatService.prepareStreamingTurn(eq(alice), eq(5L), isNull(), eq("سلام"), eq(false)))
                .thenReturn(new ChatService.PreparedTurn(hrBot, 77L, "سلام", "سلام", List.of()));

        RagCitationDto citation = new RagCitationDto("policy.pdf", "صفحه ۱", "متن مستند", 12L);
        when(llmService.retrieveRag(eq(hrBot), anyList(), eq("سلام")))
                .thenReturn(new LlmService.RagRetrievalResult("متن مستند", List.of(citation)));
        when(llmService.streamChat(eq(hrBot), anyList(), eq("سلام"), any(), any()))
                .thenReturn(Flux.just("درود", " بر شما"));

        ChatMessage savedMsg = new ChatMessage();
        savedMsg.setId(501L);
        when(chatService.finalizeStreamingTurn(eq(77L), eq(alice), eq("درود بر شما"), anyList(), anyInt()))
                .thenReturn(savedMsg);

        ChatRequest req = new ChatRequest();
        req.setChatbotId(5L);
        req.setMessage("سلام");

        MvcResult asyncResult = mockMvc.perform(post("/api/chat/stream")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(req)))
                .andExpect(request().asyncStarted())
                .andReturn();

        String ssePayload = mockMvc.perform(asyncDispatch(asyncResult))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString(StandardCharsets.UTF_8);

        assertThat(ssePayload)
                .contains("event:meta")
                .contains("\"sessionId\":77")
                .contains("event:citations")
                .contains("policy.pdf")
                .contains("event:token")
                .contains("درود")
                .contains("event:done");
    }

    @Test
    @WithMockUser(username = "bob")
    void streamMessage_regularUserWithoutCitationPermission_omitsCitationsEvent() throws Exception {
        User bob = new User();
        bob.setId(3L);
        bob.setUsername("bob");
        bob.setDepartments(Set.of(hrDept));
        bob.setRoles(Set.of(new Role("ROLE_USER", "Regular User")));

        when(userService.findByUsername("bob")).thenReturn(bob);
        when(chatService.prepareStreamingTurn(eq(bob), eq(5L), isNull(), eq("سلام"), eq(false)))
                .thenReturn(new ChatService.PreparedTurn(hrBot, 88L, "سلام", "سلام", List.of()));

        RagCitationDto citation = new RagCitationDto("policy.pdf", "صفحه ۱", "متن مستند", 12L);
        when(llmService.retrieveRag(eq(hrBot), anyList(), eq("سلام")))
                .thenReturn(new LlmService.RagRetrievalResult("متن مستند", List.of(citation)));
        when(llmService.streamChat(eq(hrBot), anyList(), eq("سلام"), any(), any()))
                .thenReturn(Flux.just("پاسخ", " عادی"));

        ChatMessage savedMsg = new ChatMessage();
        savedMsg.setId(502L);
        when(chatService.finalizeStreamingTurn(eq(88L), eq(bob), eq("پاسخ عادی"), anyList(), anyInt()))
                .thenReturn(savedMsg);

        ChatRequest req = new ChatRequest();
        req.setChatbotId(5L);
        req.setMessage("سلام");

        MvcResult asyncResult = mockMvc.perform(post("/api/chat/stream")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(req)))
                .andExpect(request().asyncStarted())
                .andReturn();

        String ssePayload = mockMvc.perform(asyncDispatch(asyncResult))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString(StandardCharsets.UTF_8);

        assertThat(ssePayload)
                .contains("event:meta")
                .contains("event:token")
                .contains("پاسخ")
                .contains("event:done")
                .doesNotContain("event:citations")
                .doesNotContain("policy.pdf");
    }

    // ── Session Rename, Pin, Search & Export ──────────────────────────────────

    @Test
    @WithMockUser(username = "alice")
    void sessionPinRenameSearchAndExport_returnExpectedPayloads() throws Exception {
        when(userService.findByUsername("alice")).thenReturn(alice);

        ChatSession session = new ChatSession();
        session.setId(42L);
        session.setTitle("عنوان جدید");
        session.setPinned(true);

        when(chatService.renameSession(42L, alice, "عنوان جدید")).thenReturn(session);
        when(chatService.togglePinSession(42L, alice)).thenReturn(session);
        when(chatService.searchSessions(eq(alice), eq(5L), eq("مرخصی"), any()))
                .thenReturn(List.of(new ChatService.SessionSummaryDto(42L, 5L, "HR Bot", "قوانین مرخصی", true, "۱۴۰۵/۰۹/۱۹")));
        when(chatService.exportSessionMarkdown(eq(42L), eq(alice), any()))
                .thenReturn("# قوانین مرخصی\n\nمتن گفتگو");

        mockMvc.perform(patch("/api/chat/session/42/rename")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"عنوان جدید\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sessionTitle").value("عنوان جدید"));

        mockMvc.perform(patch("/api/chat/session/42/pin"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pinned").value(true));

        mockMvc.perform(get("/api/chat/sessions/search").param("chatbotId", "5").param("q", "مرخصی"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value(42));

        mockMvc.perform(get("/api/chat/session/42/export"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Disposition", org.hamcrest.Matchers.containsString("conversation-42.md")));
    }

    // ── ROLE_DEPT_ADMIN Authorization & Knowledge Base Endpoints ──────────────

    @Test
    @WithMockUser(username = "alice", roles = "DEPT_ADMIN")
    void deptAdmin_canAccessDocumentsAndChatbots_butDeniedUsersAndDepartments() throws Exception {
        when(userService.findByUsername("alice")).thenReturn(alice);
        when(documentService.listDocumentsForUser(alice, false)).thenReturn(List.of());
        when(adminService.getChatBotsForDepartments(any())).thenReturn(List.of(hrBot));

        mockMvc.perform(get("/admin/documents"))
                .andExpect(status().isOk())
                .andExpect(view().name("admin/documents"));

        mockMvc.perform(get("/admin/chatbots"))
                .andExpect(status().isOk())
                .andExpect(view().name("admin/chatbots"));

        // Strictly forbidden for ROLE_DEPT_ADMIN:
        mockMvc.perform(get("/admin/users"))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/admin/departments"))
                .andExpect(status().isForbidden());
    }

    @Test
    @WithMockUser(username = "admin", roles = "ADMIN")
    void uploadDocument_admin_redirectsWithSuccessFlash() throws Exception {
        KnowledgeDocument doc = new KnowledgeDocument();
        doc.setId(1L);
        doc.setOriginalFilename("guide.txt");
        when(documentService.uploadDocuments(any(), eq(true), any(), any(), eq(true)))
                .thenReturn(List.of(doc));

        MockMultipartFile file = new MockMultipartFile(
                "files", "guide.txt", "text/plain", "متن راهنما".getBytes(StandardCharsets.UTF_8));

        mockMvc.perform(multipart("/admin/documents/upload")
                        .file(file)
                        .param("globalScope", "true")
                        .with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/admin/documents"))
                .andExpect(flash().attributeExists("success"));
    }
}
