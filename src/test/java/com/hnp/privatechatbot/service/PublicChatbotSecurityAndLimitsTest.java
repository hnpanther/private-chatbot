package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.dto.RagCitationDto;
import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.entity.Department;
import com.hnp.privatechatbot.entity.PublicChatUsage;
import com.hnp.privatechatbot.repository.ChatBotRepository;
import com.hnp.privatechatbot.repository.DepartmentRepository;
import com.hnp.privatechatbot.repository.PublicChatUsageRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Security, isolation, and operational quota test suite for isolated public (unauthenticated) chatbots.
 *
 * <p>Verifies:
 * <ul>
 *   <li>Strict {@code SCOPED}-only RAG isolation (public bots never see {@code GLOBAL} or untagged docs)</li>
 *   <li>Unauthenticated access to {@code /public/chat/{slug}} while internal paths stay locked</li>
 *   <li>Master kill switch, message length limit, per-IP hourly rate limit</li>
 *   <li>Non-resettable anonymous session token cap, per-bot daily cap, combined global daily cap, and concurrency cap</li>
 * </ul>
 */
@SpringBootTest
@TestPropertySource(properties = "app.public-chat.enabled=true")
class PublicChatbotSecurityAndLimitsTest {

    @Autowired
    private WebApplicationContext context;

    @Autowired
    private DepartmentRepository departmentRepository;

    @Autowired
    private ChatBotRepository chatBotRepository;

    @Autowired
    private PublicChatUsageRepository usageRepository;

    @Autowired
    private com.hnp.privatechatbot.repository.KnowledgeDocumentRepository documentRepository;

    @Autowired
    private AppSettingService appSettingService;

    @Autowired
    private PublicChatService publicChatService;

    @MockitoBean
    private LlmService llmService;

    private MockMvc mockMvc;
    private ChatBot publicBotA;
    private ChatBot publicBotB;
    private ChatBot privateBot;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(context)
                .apply(SecurityMockMvcConfigurers.springSecurity())
                .build();
        publicChatService.resetInMemoryGuards();
        usageRepository.deleteAll();

        appSettingService.updatePublicChatSettings(
                true, 8000L, 200000L, 50000L, 20, 3, 2000, 1024, 6, "test");

        Department dept = departmentRepository.findAll().stream().findFirst().orElseGet(() -> {
            Department d = new Department();
            d.setName("Public Test Dept");
            return departmentRepository.save(d);
        });

        publicBotA = ensureBot(dept, "Public Support A", true, "public-support-a", false);
        publicBotB = ensureBot(dept, "Public Support B", true, "public-support-b", true);
        privateBot = ensureBot(dept, "Internal Secret Bot", false, "internal-secret", false);

        RagCitationDto internalCitation = new RagCitationDto(
                "guide.pdf", "p.2", "excerpt", 1L, Set.of(RagCitationDto.Method.SEMANTIC), 0.91);
        LlmService.RagRetrievalResult mockedRag = new LlmService.RagRetrievalResult(
                "[منبع: guide.pdf | p.2]\nمتن سند", List.of(internalCitation));
        when(llmService.retrieveRag(any(), anyList(), anyString())).thenReturn(mockedRag);
        when(llmService.retrieveRag(any(), anyList(), anyString(), any())).thenReturn(mockedRag);
        when(llmService.publicChat(any(), anyList(), anyString(), any(), anyInt()))
                .thenReturn("پاسخ تستی چت‌بات عمومی برای بررسی محدودیت‌ها.");
    }

    @AfterEach
    void tearDown() {
        publicChatService.resetInMemoryGuards();
        usageRepository.deleteAll();
        appSettingService.updatePublicChatSettings(
                true, 8000L, 200000L, 50000L, 20, 3, 2000, 1024, 6, "test");
    }

    /** Nobody is signed in on the public page, so a document with a restricted audience never reaches it. */
    @Test
    void publicPageNeverSearchesDocumentsWithARestrictedAudience() throws Exception {
        com.hnp.privatechatbot.entity.KnowledgeDocument open = publicDocument("open.pdf", false);
        com.hnp.privatechatbot.entity.KnowledgeDocument secret = publicDocument("secret.pdf", true);
        try {
            when(llmService.retrieveRag(any(), anyList(), anyString(), any()))
                    .thenReturn(new LlmService.RagRetrievalResult("[منبع: open.pdf | p.1]\nمتن", List.of()));
            publicChatService.sendSync("public-support-a", "session-restricted", "سلام، مهلت چقدر است؟", "10.9.8.7");
            org.mockito.Mockito.verify(llmService).retrieveRag(any(), anyList(), anyString(), org.mockito.ArgumentMatchers.eq(Set.of(open.getId())));
            org.mockito.Mockito.verify(llmService, org.mockito.Mockito.never()).retrieveRag(any(), anyList(), anyString());
        } finally {
            documentRepository.deleteAllById(List.of(open.getId(), secret.getId()));
        }
    }

    private com.hnp.privatechatbot.entity.KnowledgeDocument publicDocument(String name, boolean restricted) {
        var doc = new com.hnp.privatechatbot.entity.KnowledgeDocument();
        doc.setOriginalFilename(name);
        doc.setStoredPath("documents/none/" + java.util.UUID.randomUUID());
        doc.setRestrictedAudience(restricted);
        doc.setAssignedChatBots(new java.util.HashSet<>(Set.of(publicBotA)));
        return documentRepository.save(doc);
    }

    @Test
    void publicBotStrictRagIsolationBlocksGlobalUntaggedAndOtherBotDocuments() {
        LlmService realLlm = new LlmService(null);

        ChatBot pub = new ChatBot();
        pub.setId(50L);
        pub.setPublicAccess(true);

        ChatBot internal = new ChatBot();
        internal.setId(51L);
        internal.setPublicAccess(false);

        Document globalDoc = Document.builder().id("g1").text("Org secret policy")
                .metadata(Map.of("document_scope", "GLOBAL")).build();
        Document untaggedDoc = Document.builder().id("u1").text("Legacy unscoped")
                .metadata(Map.of("source", "legacy.pdf")).build();
        Document otherScopedDoc = Document.builder().id("o1").text("Other bot doc")
                .metadata(Map.of("document_scope", "SCOPED", "assigned_chatbot_ids", "99")).build();
        Document disabledDoc = Document.builder().id("d1").text("Disabled doc")
                .metadata(Map.of("document_scope", KnowledgeDocumentService.DISABLED_SCOPE, "assigned_chatbot_ids", "50")).build();
        Document ownScopedDoc = Document.builder().id("s1").text("Public FAQ doc")
                .metadata(Map.of("document_scope", "SCOPED", "assigned_chatbot_ids", "50")).build();

        // Public bot sees ONLY its own SCOPED doc
        assertThat(realLlm.isDocumentVisibleToChatBot(globalDoc, pub, Set.of())).isFalse();
        assertThat(realLlm.isDocumentVisibleToChatBot(untaggedDoc, pub, Set.of())).isFalse();
        assertThat(realLlm.isDocumentVisibleToChatBot(otherScopedDoc, pub, Set.of())).isFalse();
        assertThat(realLlm.isDocumentVisibleToChatBot(disabledDoc, pub, Set.of())).isFalse();
        assertThat(realLlm.isDocumentVisibleToChatBot(ownScopedDoc, pub, Set.of())).isTrue();

        // Internal bot retains normal GLOBAL access
        assertThat(realLlm.isDocumentVisibleToChatBot(globalDoc, internal, Set.of())).isTrue();
    }

    @Test
    void publicPageOpensWithoutLoginWhilePrivateBotsAndInternalRoutesStayLocked() throws Exception {
        mockMvc.perform(get("/public/chat/public-support-a"))
                .andExpect(status().isOk());

        // Non-public bot returns 404 even if it has a slug value
        mockMvc.perform(get("/public/chat/internal-secret"))
                .andExpect(status().isNotFound());

        // Internal workspace remains strictly protected
        mockMvc.perform(get("/chat"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login"));

        // Master kill switch immediately disables all public endpoints
        appSettingService.updatePublicChatSettings(
                false, 8000L, 200000L, 50000L, 20, 3, 2000, 1024, 6, "test");
        mockMvc.perform(get("/public/chat/public-support-a"))
                .andExpect(status().isNotFound());
        mockMvc.perform(post("/api/public/chat/public-support-a/send")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"سلام\"}"))
                .andExpect(status().isNotFound());
    }

    @Test
    void enforcesIpRateLimitAndMessageLengthAndSanitizesCitations() throws Exception {
        appSettingService.updatePublicChatSettings(
                true, 50000L, 200000L, 50000L, 2, 3, 120, 1024, 6, "test");

        // Oversized prompt -> 400
        String tooLong = "ا".repeat(125);
        mockMvc.perform(post("/api/public/chat/public-support-a/send")
                        .with(req -> { req.setRemoteAddr("10.0.0.10"); return req; })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"" + tooLong + "\"}"))
                .andExpect(status().isBadRequest());

        // Bot A hides sources (publicShowSources=false); Bot B shows sanitized source without score/method
        mockMvc.perform(post("/api/public/chat/public-support-a/send")
                        .with(req -> { req.setRemoteAddr("10.0.0.10"); return req; })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"سوال اول\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.citations.length()").value(0));

        mockMvc.perform(post("/api/public/chat/public-support-b/send")
                        .with(req -> { req.setRemoteAddr("10.0.0.10"); return req; })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"سوال دوم\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.citations[0].source").value("guide.pdf"))
                .andExpect(jsonPath("$.citations[0].semanticScore").doesNotExist())
                .andExpect(jsonPath("$.citations[0].methods").doesNotExist());

        // 3rd request from same IP exceeds ipRequestsPerHour=2 -> 429
        mockMvc.perform(post("/api/public/chat/public-support-a/send")
                        .with(req -> { req.setRemoteAddr("10.0.0.10"); return req; })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"سوال سوم\"}"))
                .andExpect(status().isTooManyRequests());

        // A refused request creates no server session, and the model of bot A never saw the file name
        assertThat(mockMvc.perform(post("/api/public/chat/public-support-a/send")
                        .with(req -> { req.setRemoteAddr("10.0.0.10"); return req; })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"سوال چهارم\"}"))
                .andReturn().getRequest().getSession(false)).isNull();
        org.mockito.ArgumentCaptor<LlmService.RagRetrievalResult> evidence =
                org.mockito.ArgumentCaptor.forClass(LlmService.RagRetrievalResult.class);
        org.mockito.Mockito.verify(llmService, org.mockito.Mockito.atLeastOnce())
                .publicChat(any(), anyList(), anyString(), evidence.capture(), anyInt());
        assertThat(evidence.getAllValues().getFirst().contextText()).contains("متن سند").doesNotContain("guide.pdf");
        assertThat(evidence.getAllValues().get(1).contextText()).contains("guide.pdf");

        // Different IP is unaffected -> 200
        mockMvc.perform(post("/api/public/chat/public-support-a/send")
                        .with(req -> { req.setRemoteAddr("10.0.0.11"); return req; })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"سوال از IP دیگر\"}"))
                .andExpect(status().isOk());
    }

    @Test
    void enforcesNonResettableSessionTokenCapAndPerBotAndGlobalDailyCaps() throws Exception {
        // Tiny session token cap = 15 tokens (1 reply consumes > 15 tokens)
        appSettingService.updatePublicChatSettings(
                true, 15L, 200000L, 50000L, 50, 3, 2000, 1024, 6, "test");

        MockHttpSession session = new MockHttpSession();
        mockMvc.perform(post("/api/public/chat/public-support-a/send")
                        .session(session)
                        .with(req -> { req.setRemoteAddr("10.0.0.20"); return req; })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"سلام\"}"))
                .andExpect(status().isOk());

        // Resetting conversation history MUST NOT reset the session token cap
        mockMvc.perform(post("/api/public/chat/public-support-a/reset").session(session))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/public/chat/public-support-a/send")
                        .session(session)
                        .with(req -> { req.setRemoteAddr("10.0.0.20"); return req; })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"سوال بعدی پس از ریست\"}"))
                .andExpect(status().isTooManyRequests());

        // Per-bot daily cap reached on Bot A blocks Bot A even on a brand new session, while Bot B still works
        appSettingService.updatePublicChatSettings(
                true, 50000L, 200000L, 100L, 50, 3, 2000, 1024, 6, "test");
        PublicChatUsage usageA = usageRepository.findByUsageDateAndChatbotId(LocalDate.now(), publicBotA.getId())
                .orElseGet(() -> new PublicChatUsage(LocalDate.now(), publicBotA.getId()));
        usageA.setTotalTokens(100L);
        usageRepository.save(usageA);

        mockMvc.perform(post("/api/public/chat/public-support-a/send")
                        .with(req -> { req.setRemoteAddr("10.0.0.21"); return req; })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"تست سقف روزانه بات\"}"))
                .andExpect(status().isTooManyRequests());

        mockMvc.perform(post("/api/public/chat/public-support-b/send")
                        .with(req -> { req.setRemoteAddr("10.0.0.21"); return req; })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"تست بات دیگر\"}"))
                .andExpect(status().isOk());

        // Global combined daily cap across ALL public chatbots blocks Bot B as well
        appSettingService.updatePublicChatSettings(
                true, 50000L, 100L, 50000L, 50, 3, 2000, 1024, 6, "test");
        mockMvc.perform(post("/api/public/chat/public-support-b/send")
                        .with(req -> { req.setRemoteAddr("10.0.0.22"); return req; })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"تست سقف کل عمومی\"}"))
                .andExpect(status().isTooManyRequests());
    }

    @Test
    void enforcesDedicatedPublicConcurrencyCeiling() {
        appSettingService.updatePublicChatSettings(
                true, 50000L, 200000L, 50000L, 50, 1, 2000, 1024, 6, "test");

        PublicChatService.PreparedPublicTurn held = publicChatService.prepareTurn(
                "public-support-a", "sess-1", "10.0.0.30", "درخواست اول");
        try {
            assertThatThrownBy(() -> publicChatService.prepareTurn(
                    "public-support-a", "sess-2", "10.0.0.31", "درخواست هم‌زمان دوم"))
                    .isInstanceOf(PublicChatService.PublicChatException.class)
                    .extracting(ex -> ((PublicChatService.PublicChatException) ex).status())
                    .isEqualTo(429);
        } finally {
            held.slot().close();
        }

        // After releasing slot, next request succeeds
        PublicChatService.PreparedPublicTurn next = publicChatService.prepareTurn(
                "public-support-a", "sess-2", "10.0.0.31", "درخواست پس از آزاد شدن ظرفیت");
        next.slot().close();
    }

    private ChatBot ensureBot(Department dept, String name, boolean publicAccess, String slug, boolean showSources) {
        return chatBotRepository.findByPublicSlugIgnoreCase(slug).map(existing -> {
            existing.setPublicAccess(publicAccess);
            existing.setPublicShowSources(showSources);
            existing.setActive(true);
            return chatBotRepository.save(existing);
        }).orElseGet(() -> {
            ChatBot bot = new ChatBot();
            bot.setName(name);
            bot.setDepartment(dept);
            bot.setActive(true);
            bot.setRagEnabled(true);
            bot.setPublicAccess(publicAccess);
            bot.setPublicSlug(slug);
            bot.setPublicShowSources(showSources);
            return chatBotRepository.save(bot);
        });
    }
}
