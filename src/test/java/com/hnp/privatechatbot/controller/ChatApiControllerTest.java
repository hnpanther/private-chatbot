package com.hnp.privatechatbot.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hnp.privatechatbot.config.DataInitializer;
import com.hnp.privatechatbot.dto.ChatRequest;
import com.hnp.privatechatbot.dto.ReplyFile;
import com.hnp.privatechatbot.entity.ChatSession;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.service.ChatService;
import com.hnp.privatechatbot.service.LlmService;
import com.hnp.privatechatbot.service.SpreadsheetAnalysisService;
import com.hnp.privatechatbot.service.UserService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
class ChatApiControllerTest {

    @Autowired WebApplicationContext wac;

    @MockitoBean ChatService chatService;
    @MockitoBean UserService userService;
    @MockitoBean LlmService llmService;
    @MockitoBean DataInitializer dataInitializer;
    @MockitoBean SpreadsheetAnalysisService spreadsheetAnalysisService;

    private final ObjectMapper objectMapper = new ObjectMapper();

    MockMvc mockMvc;

    private User mockUser;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(wac)
                .apply(SecurityMockMvcConfigurers.springSecurity())
                .build();

        mockUser = new User();
        mockUser.setId(1L);
        mockUser.setUsername("alice");
    }

    // ── POST /api/chat/send ────────────────────────────────────────────────────

    @Test
    void sendMessage_unauthenticated_redirectsToLogin() throws Exception {
        mockMvc.perform(post("/api/chat/send")
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"chatbotId\":1,\"message\":\"Hello\"}"))
                .andExpect(status().is3xxRedirection());
    }

    @Test
    @WithMockUser(username = "alice")
    void sendMessage_authenticated_returns200WithAnswer() throws Exception {
        when(userService.findByUsername("alice")).thenReturn(mockUser);
        when(chatService.sendMessage(any(), eq(1L), isNull(), eq("Hello"), any(), any(), any(), any(), anyBoolean()))
                .thenReturn(new ChatService.ChatResult(10L, "Hello", "Hi there!"));

        ChatRequest req = new ChatRequest();
        req.setChatbotId(1L);
        req.setMessage("Hello");

        mockMvc.perform(post("/api/chat/send")
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(req)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.answer").value("Hi there!"))
                .andExpect(jsonPath("$.sessionId").value(10));
    }

    @Test
    @WithMockUser(username = "alice")
    void sendMessage_serviceThrowsSecurityException_returns403() throws Exception {
        when(userService.findByUsername("alice")).thenReturn(mockUser);
        when(chatService.sendMessage(any(), anyLong(), any(), anyString(), any(), any(), any(), any(), anyBoolean()))
                .thenThrow(new SecurityException("Access denied"));

        ChatRequest req = new ChatRequest();
        req.setChatbotId(99L);
        req.setMessage("Hello");

        mockMvc.perform(post("/api/chat/send")
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(req)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.success").value(false));
    }

    @Test
    @WithMockUser(username = "alice")
    void sendMessage_serviceThrowsRuntimeException_returns500() throws Exception {
        when(userService.findByUsername("alice")).thenReturn(mockUser);
        when(chatService.sendMessage(any(), anyLong(), any(), anyString(), any(), any(), any(), any(), anyBoolean()))
                .thenThrow(new RuntimeException("LLM error"));

        ChatRequest req = new ChatRequest();
        req.setChatbotId(1L);
        req.setMessage("Hello");

        mockMvc.perform(post("/api/chat/send")
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(req)))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.success").value(false));
    }

    @Test
    @WithMockUser(username = "alice")
    void sendMessage_nullChatbotId_returns400() throws Exception {
        ChatRequest req = new ChatRequest();
        req.setMessage("Hello"); // chatbotId is null → @NotNull fails

        mockMvc.perform(post("/api/chat/send")
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(req)))
                .andExpect(status().isBadRequest());
    }

    @Test
    @WithMockUser(username = "alice")
    void sendMessage_blankMessage_returns400() throws Exception {
        ChatRequest req = new ChatRequest();
        req.setChatbotId(1L);
        req.setMessage("   "); // @NotBlank fails

        mockMvc.perform(post("/api/chat/send")
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(req)))
                .andExpect(status().isBadRequest());
    }

    // ── POST /api/chat/session/new ─────────────────────────────────────────────

    @Test
    @WithMockUser(username = "alice")
    void newSession_authenticated_returnsSessionId() throws Exception {
        when(userService.findByUsername("alice")).thenReturn(mockUser);
        ChatSession created = new ChatSession();
        created.setId(50L);
        created.setTitle("New conversation");
        when(chatService.createSession(any(), eq(1L))).thenReturn(created);

        mockMvc.perform(post("/api/chat/session/new").with(csrf()).param("chatbotId", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sessionId").value(50))
                .andExpect(jsonPath("$.success").value(true));
    }

    @Test
    void newSession_unauthenticated_redirectsToLogin() throws Exception {
        mockMvc.perform(post("/api/chat/session/new").with(csrf()).param("chatbotId", "1"))
                .andExpect(status().is3xxRedirection());
    }

    // ── DELETE /api/chat/session/{id} ──────────────────────────────────────────

    @Test
    @WithMockUser(username = "alice")
    void deleteSession_authenticated_returns204() throws Exception {
        when(userService.findByUsername("alice")).thenReturn(mockUser);

        mockMvc.perform(delete("/api/chat/session/100").with(csrf()))
                .andExpect(status().isNoContent());
    }

    @Test
    void deleteSession_unauthenticated_redirectsToLogin() throws Exception {
        mockMvc.perform(delete("/api/chat/session/100").with(csrf()))
                .andExpect(status().is3xxRedirection());
    }

    @Test
    @WithMockUser(username = "alice")
    void exportReply_returnsTheFileChosenByTheServer() throws Exception {
        when(userService.findByUsername("alice")).thenReturn(mockUser);
        when(chatService.exportReply(mockUser, 8L, "pdf", null))
                .thenReturn(new ReplyFile(new byte[] {'%', 'P', 'D', 'F'}, "reply-8.pdf", "application/pdf"));

        mockMvc.perform(get("/api/chat/message/8/export").param("format", "pdf"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Disposition", org.hamcrest.Matchers.containsString("reply-8.pdf")))
                .andExpect(content().contentType("application/pdf"));
    }

    @Test
    void exportReply_unauthenticated_redirectsToLogin() throws Exception {
        mockMvc.perform(get("/api/chat/message/8/export").param("format", "pdf"))
                .andExpect(status().is3xxRedirection());
    }

    @Test
    @WithMockUser(username = "alice")
    void exportAnalysisReport_returnsTheSnapshotFile() throws Exception {
        when(userService.findByUsername("alice")).thenReturn(mockUser);
        when(spreadsheetAnalysisService.exportReport(mockUser, "r1", "pdf"))
                .thenReturn(new ReplyFile(new byte[] {'%', 'P', 'D', 'F'}, "report-v1.pdf", "application/pdf"));

        mockMvc.perform(get("/api/chat/analysis/reports/r1/export").param("format", "pdf"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Disposition", org.hamcrest.Matchers.containsString("report-v1.pdf")))
                .andExpect(content().contentType("application/pdf"));
    }

    @Test
    @WithMockUser(username = "alice")
    void exportAnalysisReport_missing_is400() throws Exception {
        when(userService.findByUsername("alice")).thenReturn(mockUser);
        when(spreadsheetAnalysisService.exportReport(mockUser, "missing", "xlsx"))
                .thenThrow(new IllegalArgumentException("گزارش پیدا نشد"));

        mockMvc.perform(get("/api/chat/analysis/reports/missing/export").param("format", "xlsx"))
                .andExpect(status().isBadRequest())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("گزارش پیدا نشد")));
    }
}
