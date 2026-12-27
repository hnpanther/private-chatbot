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
import reactor.core.publisher.Sinks;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;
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
        lenient().when(chatService.openEvidence(any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean(), any()))
                .thenReturn(new ChatService.OpenedEvidence("", LlmService.RagRetrievalResult.empty(), List.of()));
    }

    /** Fences can span model tokens even at the last character of a stream. */
    @Test
    @WithMockUser(username = "alice")
    void streamPublishesValidatedRangesAndPreservesRawTokens() throws Exception {
        when(userService.findByUsername("alice")).thenReturn(alice);
        when(chatService.prepareStreamingTurn(alice, 5L, null, "table", false))
                .thenReturn(new ChatService.PreparedTurn(hrBot, 77L, "table", "table", List.of()));
        String reply = """
                ```table
                {"columns":["Month"],"rows":[["April"]]}
                ```""";
        when(llmService.streamChat(eq(hrBot), anyList(), eq("table"), any(), any()))
                .thenReturn(Flux.just(reply.substring(0, 2), reply.substring(2)));
        var result = mockMvc.perform(post("/api/chat/stream")
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"chatbotId":5,"message":"table"}
                                """))
                .andExpect(request().asyncStarted()).andReturn();
        String body = mockMvc.perform(asyncDispatch(result)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(body).contains("event:token", "event:blocks", "April", "event:done");
        verify(chatService).finalizeStreamingTurn(argThat((ChatService.PreparedTurn t) -> t != null && t.sessionId() == 77L), eq(alice), eq(reply), anyList(), anyInt(),
                argThat(blocks -> blocks.size() == 1 && blocks.getFirst().type().equals("table")));
    }

    /** Reproduce an empty stream followed by a chart without replaying prompt persistence or retrieval. */
    @Test
    @WithMockUser(username = "alice")
    void emptyStreamRetriesOnlyInferenceAndSavesOneChart() throws Exception {
        when(userService.findByUsername("alice")).thenReturn(alice);
        when(chatService.prepareStreamingTurn(alice, 5L, null, "chart", false))
                .thenReturn(new ChatService.PreparedTurn(hrBot, 77L, "chart", "chart", List.of()));
        var rag = LlmService.RagRetrievalResult.empty();
        String reply = """
                ```chart
                {"chartType":"bar","categories":["A","B","C"],"series":[{"name":"Count","data":[12,15,20]}]}
                ```""";
        when(llmService.streamChat(eq(hrBot), anyList(), eq("chart"), eq(rag), any()))
                .thenReturn(Flux.empty()).thenReturn(Flux.just(reply));

        var result = mockMvc.perform(post("/api/chat/stream")
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"chatbotId":5,"message":"chart"}
                                """))
                .andExpect(request().asyncStarted()).andReturn();
        String body = mockMvc.perform(asyncDispatch(result)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(body).containsSubsequence("event:meta", "event:retry", "event:token", "event:blocks", "event:done")
                .doesNotContain("event:error").containsOnlyOnce("event:meta");
        verify(chatService).prepareStreamingTurn(alice, 5L, null, "chart", false);
        verify(chatService).openEvidence(eq(alice), eq(hrBot), eq(77L), any(), eq("chart"), any(), any(), any(), eq(false), any());
        verify(llmService, org.mockito.Mockito.times(2)).streamChat(eq(hrBot), anyList(), eq("chart"), eq(rag), any());
        verify(chatService).finalizeStreamingTurn(argThat((ChatService.PreparedTurn t) -> t != null && t.sessionId() == 77L), eq(alice), eq(reply), anyList(), anyInt(),
                argThat(blocks -> blocks.size() == 1 && blocks.getFirst().type().equals("chart")));
    }

    // ── SSE Token Streaming ───────────────────────────────────────────────────

    @Test
    @WithMockUser(username = "alice")
    void streamMessage_emitsMetaCitationsTokenAndDoneSseEvents() throws Exception {
        when(userService.findByUsername("alice")).thenReturn(alice);
        when(chatService.prepareStreamingTurn(eq(alice), eq(5L), isNull(), eq("سلام"), eq(false)))
                .thenReturn(new ChatService.PreparedTurn(hrBot, 77L, "سلام", "سلام", List.of()));

        RagCitationDto citation = new RagCitationDto("policy.pdf", "صفحه ۱", "متن مستند", 12L, Set.of(RagCitationDto.Method.EXACT));
        when(chatService.openEvidence(eq(alice), eq(hrBot), any(), any(), eq("سلام"), any(), any(), any(), anyBoolean(), any()))
                .thenReturn(new ChatService.OpenedEvidence("",
                        new LlmService.RagRetrievalResult("متن مستند", List.of(citation)), List.of()));
        when(llmService.streamChat(eq(hrBot), anyList(), eq("سلام"), any(), any()))
                .thenReturn(Flux.just("درود", " بر شما"));

        ChatMessage savedMsg = new ChatMessage();
        savedMsg.setId(501L);
        when(chatService.finalizeStreamingTurn(argThat((ChatService.PreparedTurn t) -> t != null && t.sessionId() == 77L), eq(alice), eq("درود بر شما"), anyList(), anyInt(), anyList()))
                .thenReturn(savedMsg);

        ChatRequest req = new ChatRequest();
        req.setChatbotId(5L);
        req.setMessage("سلام");

        MvcResult asyncResult = mockMvc.perform(post("/api/chat/stream")
                        .with(csrf())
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
                .doesNotContain("methods", "EXACT")
                .contains("event:token")
                .contains("درود")
                .contains("event:done");
    }

    /** REST and SSE must share session exclusion even for a newly allocated session. */
    @Test
    @WithMockUser(username = "alice")
    void activeStreamRejectsOverlappingTurnsAndReleasesSessionAfterFailure() throws Exception {
        when(userService.findByUsername("alice")).thenReturn(alice);
        when(chatService.prepareStreamingTurn(alice, 5L, null, "hello", false))
                .thenReturn(new ChatService.PreparedTurn(hrBot, 77L, "hello", "hello", List.of()));
        var finish = Sinks.<String>one();
        when(llmService.streamChat(eq(hrBot), anyList(), eq("hello"), any(), any()))
                .thenReturn(Flux.just("partial").concatWith(finish.asMono()));

        ChatRequest request = new ChatRequest();
        request.setChatbotId(5L);
        request.setMessage("hello");
        MvcResult stream = mockMvc.perform(post("/api/chat/stream")
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(request)))
                .andExpect(request().asyncStarted()).andReturn();
        request.setSessionId(77L);
        String payload = objectMapper.writeValueAsString(request);
        try {
            for (String endpoint : List.of("/api/chat/send", "/api/chat/stream")) {
                mockMvc.perform(post(endpoint).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(payload))
                        .andExpect(status().isTooManyRequests())
                        .andExpect(header().string("Retry-After", "2"))
                        .andExpect(jsonPath("$.success").value(false));
            }
        } finally {
            finish.tryEmitError(new IllegalStateException("Provider stopped"));
        }
        String events = mockMvc.perform(asyncDispatch(stream)).andReturn().getResponse().getContentAsString();
        assertThat(events).contains("event:error").doesNotContain("event:done");
        verify(chatService).finalizeStreamingTurn(argThat((ChatService.PreparedTurn t) -> t != null && t.sessionId() == 77L), eq(alice), eq("partial"), anyList(), anyInt(), anyList());

        when(chatService.sendMessage(eq(alice), eq(5L), eq(77L), eq("hello"), any(), any(), any(), any(), anyBoolean()))
                .thenReturn(new ChatService.ChatResult(77L, "hello", "ok"));
        mockMvc.perform(post("/api/chat/send").with(csrf()).contentType(MediaType.APPLICATION_JSON).content(payload))
                .andExpect(status().isOk());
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

        RagCitationDto citation = new RagCitationDto("policy.pdf", "صفحه ۱", "متن مستند", 12L, Set.of(RagCitationDto.Method.EXACT));
        when(chatService.openEvidence(eq(bob), eq(hrBot), any(), any(), eq("سلام"), any(), any(), any(), anyBoolean(), any()))
                .thenReturn(new ChatService.OpenedEvidence("",
                        new LlmService.RagRetrievalResult("متن مستند", List.of(citation)), List.of()));
        when(llmService.streamChat(eq(hrBot), anyList(), eq("سلام"), any(), any()))
                .thenReturn(Flux.just("پاسخ", " عادی"));

        ChatMessage savedMsg = new ChatMessage();
        savedMsg.setId(502L);
        when(chatService.finalizeStreamingTurn(argThat((ChatService.PreparedTurn t) -> t != null && t.sessionId() == 88L), eq(bob), eq("پاسخ عادی"), anyList(), anyInt(), anyList()))
                .thenReturn(savedMsg);

        ChatRequest req = new ChatRequest();
        req.setChatbotId(5L);
        req.setMessage("سلام");

        MvcResult asyncResult = mockMvc.perform(post("/api/chat/stream")
                        .with(csrf())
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
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"عنوان جدید\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sessionTitle").value("عنوان جدید"));

        mockMvc.perform(patch("/api/chat/session/42/pin").with(csrf()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pinned").value(true));

        mockMvc.perform(get("/api/chat/sessions/search").param("chatbotId", "5").param("q", "مرخصی"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value(42));

        mockMvc.perform(get("/api/chat/session/42/export"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Disposition", org.hamcrest.Matchers.containsString("conversation-42.md")));
    }

    /** Stubs the page and totals read by the document list. */
    private void listDocuments(boolean fullAdmin, KnowledgeDocument... rows) {
        when(documentService.searchDocuments(alice, fullAdmin, "", null,
                com.hnp.privatechatbot.repository.DocumentFilters.State.ALL, 0))
                .thenReturn(com.hnp.privatechatbot.dto.PageView.of(List.of(rows), "", 0, d -> ""));
        when(documentService.countDocuments(alice, fullAdmin))
                .thenReturn(new KnowledgeDocumentService.DocumentCounts(rows.length, 0, 0, 0));
    }

    // ── ROLE_DEPT_ADMIN Authorization & Knowledge Base Endpoints ──────────────

    @Test
    @WithMockUser(username = "alice", roles = "DEPT_ADMIN")
    void deptAdmin_canAccessDocumentsAndChatbots_butDeniedUsersAndDepartments() throws Exception {
        when(userService.findByUsername("alice")).thenReturn(alice);
        listDocuments(false);
        when(adminService.getChatBotsForDepartments(any())).thenReturn(List.of(hrBot));

        mockMvc.perform(get("/admin/documents"))
                .andExpect(status().isOk())
                .andExpect(view().name("admin/documents"));

        mockMvc.perform(get("/admin/chatbots"))
                .andExpect(status().isOk())
                .andExpect(view().name("admin/chatbots"))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("/admin/chatbots/5/delete"))))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("editBot(this)"))));

        when(adminService.getChatBotById(5L)).thenReturn(java.util.Optional.of(hrBot));
        when(adminService.expandDepartmentsWithDescendants(any())).thenReturn(Set.of(hrDept));
        mockMvc.perform(post("/admin/chatbots/5/toggle").with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/admin/chatbots"));
        verify(adminService).toggleChatBotActive(5L);

        mockMvc.perform(post("/admin/chatbots/save").with(csrf())
                        .param("id", "5")
                        .param("name", "changed")
                        .param("departmentId", "1"))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/admin/chatbots/5/delete").with(csrf()))
                .andExpect(status().isForbidden());
        verify(adminService, org.mockito.Mockito.never()).saveChatBot(any());
        verify(adminService, org.mockito.Mockito.never()).deleteChatBot(any());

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

    @Autowired org.springframework.jdbc.core.JdbcTemplate db;
    @Autowired com.hnp.privatechatbot.repository.DocumentCatalogRepository catalog;
    @Autowired com.hnp.privatechatbot.service.DocumentCatalogService catalogService;

    @Test
    @WithMockUser(username = "alice", roles = "ADMIN")
    @org.springframework.transaction.annotation.Transactional
    void reviewedMetadataFollowsLiveAssignmentsAndSurvivesReindex() throws Exception {
        db.update("INSERT INTO departments(id,active,name) VALUES (8001,true,'Catalog')");
        db.update("INSERT INTO chatbots(id,active,llm_provider,name,department_id) VALUES (8001,true,'GLOBAL','Test',8001)");
        db.update("""
                INSERT INTO knowledge_documents(id,chunk_count,created_at,extracted_chars,file_size,global_scope,
                    ocr_used,original_filename,page_count,status,stored_path,updated_at)
                VALUES (8001,1,CURRENT_TIMESTAMP,20,20,false,false,'TE-03015.pdf',1,'INDEXED','test',CURRENT_TIMESTAMP)
                """);
        db.update("INSERT INTO knowledge_document_chatbots(document_id,chatbot_id) VALUES (8001,8001)");
        KnowledgeDocument doc = new KnowledgeDocument();
        doc.setId(8001L);
        doc.setStatus(KnowledgeDocument.Status.INDEXED);
        doc.setOriginalFilename("TE-03015.pdf");
        doc.setCreatedAt(java.time.LocalDateTime.now());
        when(userService.findByUsername("alice")).thenReturn(alice);
        listDocuments(true, doc);
        var chunks = List.of(new org.springframework.ai.document.Document("موضوع: خرید تجهیزات"));
        catalogService.indexed(doc, chunks);
        assertThat(catalog.visible(8001,"TENDER")).hasSize(1);
        assertThat(catalog.visible(8002,"TENDER")).isEmpty();
        assertThat(catalog.visible(8001,"CONTRACT")).isEmpty();
        mockMvc.perform(get("/admin/documents")).andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("data-subject=\"خرید تجهیزات\"")));
        mockMvc.perform(post("/admin/documents/8001/catalog").with(csrf())
                        .param("type","TENDER").param("number","TE-03015").param("title","Tender")
                        .param("subject","Reviewed").param("location","1").param("revision","00")
                        .param("summary","").param("keywords","").param("attributes","{}"))
                .andExpect(flash().attributeExists("success"));
        catalogService.indexed(doc, chunks);
        assertThat(catalog.visible(8001,"TENDER").getFirst().subject()).isEqualTo("Reviewed");
        assertThat(catalog.pending(8000,true)).isEmpty();
        db.update("DELETE FROM knowledge_document_chatbots WHERE document_id=8001");
        assertThat(catalog.visible(8001,"TENDER")).isEmpty();
        db.update("UPDATE knowledge_documents SET global_scope=true WHERE id=8001");
        assertThat(catalog.visible(8002,"TENDER")).hasSize(1);
        db.update("UPDATE knowledge_documents SET enabled=false WHERE id=8001");
        assertThat(catalog.visible(8002,"TENDER")).isEmpty();
        assertThat(catalog.countVisible(8002,"TENDER")).isZero();
        db.update("UPDATE knowledge_documents SET enabled=true WHERE id=8001");
        db.update("UPDATE knowledge_documents SET status='FAILED' WHERE id=8001");
        assertThat(catalog.visible(8002,"TENDER")).isEmpty();
        db.update("DELETE FROM knowledge_documents WHERE id=8001");
        assertThat(db.queryForObject("SELECT count(*) FROM document_metadata WHERE document_id=8001",Long.class)).isZero();
    }

    @Test
    @WithMockUser(username = "alice", roles = "DEPT_ADMIN")
    void departmentAdministratorCannotRefreshOrganizationCatalog() throws Exception {
        mockMvc.perform(post("/admin/documents/catalog/rebuild").with(csrf())).andExpect(status().isForbidden());
        mockMvc.perform(post("/admin/documents/reindex-all").with(csrf())).andExpect(status().isForbidden());
        mockMvc.perform(post("/admin/documents/42/reindex").with(csrf())).andExpect(status().isForbidden());
        org.mockito.Mockito.verify(documentService, org.mockito.Mockito.never()).triggerReindex(any(), any(), anyBoolean());
        org.mockito.Mockito.verify(documentService, org.mockito.Mockito.never()).triggerReindexAll(any(), anyBoolean());
    }

    @Test
    @WithMockUser(username="alice",roles="DEPT_ADMIN")
    void jobControlsStayWithinDepartmentAndRenderStatus() throws Exception {
        when(userService.findByUsername("alice")).thenReturn(alice);
        var doc = new KnowledgeDocument();
        doc.setId(42L);
        doc.setOriginalFilename("project.txt");
        var docs = List.of(doc);
        listDocuments(false, doc);
        when(documentService.findDocuments(alice, false, List.of(42L))).thenReturn(docs);
        when(documentService.jobViews(docs)).thenReturn(java.util.Map.of(42L,
                new com.hnp.privatechatbot.repository.DocumentJobRepository.View(
                        "RUNNING","EMBEDDING",1,63,2,null,java.time.LocalDateTime.now())));
        mockMvc.perform(get("/admin/documents")).andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("data-job=\"42\"")))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("/admin/documents/reindex-all"))))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("/admin/documents/42/reindex"))));
        mockMvc.perform(get("/admin/documents/status").param("ids", "42"))
                .andExpect(jsonPath("$.documents[0].job.progress").value(63))
                .andExpect(jsonPath("$.counts.total").value(1));
        when(documentService.controlJob(42L,"pause",alice,false)).thenReturn(true);
        mockMvc.perform(post("/admin/documents/42/job").with(csrf()).param("action","pause"))
                .andExpect(flash().attributeExists("success"));
        when(documentService.controlJob(43L,"pause",alice,false)).thenThrow(new SecurityException());
        mockMvc.perform(post("/admin/documents/43/job").with(csrf()).param("action","pause"))
                .andExpect(status().isForbidden());
    }

    /** One refused document must neither be deleted nor block the permitted ones. */
    @Test
    @WithMockUser(username = "alice", roles = "DEPT_ADMIN")
    void bulkDeleteChecksEveryDocumentSeparately() throws Exception {
        when(userService.findByUsername("alice")).thenReturn(alice);
        org.mockito.Mockito.doThrow(new SecurityException("denied"))
                .when(documentService).deleteDocument(2L, alice, false);
        mockMvc.perform(post("/admin/documents/delete").param("ids", "1,2,3").with(csrf()))
                .andExpect(redirectedUrl("/admin/documents"))
                .andExpect(flash().attribute("success", org.hamcrest.Matchers.startsWith("2 ")))
                .andExpect(flash().attribute("error", org.hamcrest.Matchers.startsWith("1 ")));
        verify(documentService).deleteDocument(1L, alice, false);
        verify(documentService).deleteDocument(3L, alice, false);
    }

    @Test
    @WithMockUser(username = "bob", roles = "USER")
    void regularUserCannotBulkDeleteOrUploadDocuments() throws Exception {
        mockMvc.perform(post("/admin/documents/delete").param("ids", "1").with(csrf())).andExpect(status().isForbidden());
        mockMvc.perform(multipart("/admin/documents/upload-file")
                .file(new MockMultipartFile("file", "a.txt", "text/plain", new byte[]{65})).with(csrf()))
                .andExpect(status().isForbidden());
    }

    @Test
    @WithMockUser(username = "alice", roles = "DEPT_ADMIN")
    void singleFileUploadReportsItsOwnOutcome() throws Exception {
        when(userService.findByUsername("alice")).thenReturn(alice);
        var file = new MockMultipartFile("file", "a.txt", "text/plain", new byte[]{65});
        when(documentService.uploadDocuments(any(), eq(false), eq(List.of(5L)), eq(alice), eq(false)))
                .thenReturn(List.of(new KnowledgeDocument())).thenReturn(List.of())
                .thenThrow(new IllegalArgumentException("no bot"));
        for (String expected : List.of("ADDED", "DUPLICATE", "ERROR")) {
            mockMvc.perform(multipart("/admin/documents/upload-file").file(file).param("chatbotIds", "5").with(csrf()))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.status").value(expected));
        }
    }

    @Test
    @WithMockUser(username = "alice", roles = "DEPT_ADMIN")
    void disablingChecksEveryDocumentAndDeletesNothing() throws Exception {
        when(userService.findByUsername("alice")).thenReturn(alice);
        org.mockito.Mockito.doThrow(new SecurityException("denied"))
                .when(documentService).setEnabled(2L, false, alice, false);
        mockMvc.perform(post("/admin/documents/enabled").param("ids", "1,2").param("enabled", "false").with(csrf()))
                .andExpect(redirectedUrl("/admin/documents"))
                .andExpect(flash().attributeExists("success", "error"));
        verify(documentService).setEnabled(1L, false, alice, false);
        verify(documentService, org.mockito.Mockito.never()).deleteDocument(any(), any(), anyBoolean());
    }

    /** Every selected document is checked on its own, and an unknown state changes nothing. */
    @Test
    @WithMockUser(username = "admin", roles = {"ADMIN"})
    void validityIsChangedForTheSelectionAndRefusesUnknownStates() throws Exception {
        mockMvc.perform(post("/admin/documents/validity").param("ids", "1,2").param("validity", "SUPERSEDED").with(csrf()))
                .andExpect(redirectedUrl("/admin/documents"));
        verify(documentService).setValidity(eq(1L), eq(com.hnp.privatechatbot.entity.KnowledgeDocument.Validity.SUPERSEDED), any(), eq(true));
        verify(documentService).setValidity(eq(2L), eq(com.hnp.privatechatbot.entity.KnowledgeDocument.Validity.SUPERSEDED), any(), eq(true));
        mockMvc.perform(post("/admin/documents/validity").param("ids", "3").param("validity", "AUTO").with(csrf()));
        verify(documentService).setValidity(eq(3L), eq(null), any(), eq(true));
        mockMvc.perform(post("/admin/documents/validity").param("ids", "4").param("validity", "X").with(csrf()));
        verify(documentService, org.mockito.Mockito.never()).setValidity(eq(4L), any(), any(), eq(true));
        mockMvc.perform(post("/admin/documents/validity").param("ids", "4").param("validity", "DRAFT")).andExpect(status().isForbidden());
    }
}
