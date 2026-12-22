package com.hnp.privatechatbot.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hnp.privatechatbot.entity.AttachmentFormat;
import com.hnp.privatechatbot.entity.AttachmentState;
import com.hnp.privatechatbot.entity.ChatAttachment;
import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.entity.ChatMessage;
import com.hnp.privatechatbot.entity.ChatSession;
import com.hnp.privatechatbot.entity.Department;
import com.hnp.privatechatbot.entity.Permission;
import com.hnp.privatechatbot.entity.Role;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.repository.ChatAttachmentRepository;
import com.hnp.privatechatbot.repository.ChatBotRepository;
import com.hnp.privatechatbot.repository.ChatMessageRepository;
import com.hnp.privatechatbot.repository.ChatSessionRepository;
import com.hnp.privatechatbot.repository.DepartmentRepository;
import com.hnp.privatechatbot.repository.UserRepository;
import com.hnp.privatechatbot.service.ApiKeyService;
import com.hnp.privatechatbot.service.PgVectorJdbcChunkStore;
import com.hnp.privatechatbot.service.RoleService;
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
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * End-to-end MockMvc integration tests verifying:
 * <ul>
 *   <li>Stateless {@code pck_...} API Key authentication on {@code /api/v1/external/**} (JSON 401 on missing/revoked keys)</li>
 *   <li>Multipart file + pre-embedded chunks upload, document lookup, and deletion by {@code documentId}</li>
 *   <li>Admin Role Groups ({@code /admin/roles}), API Keys ({@code /admin/api-keys}), Global Token Settings ({@code /admin/settings}),
 *       and Chat Auditing ({@code /admin/chats}) with custom cloned group {@code PERM_*} authorities</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = "spring.jpa.open-in-view=false")
class ExternalRagAndRolesControllerTest {

    @Autowired WebApplicationContext wac;
    @Autowired ApiKeyService apiKeyService;
    @Autowired RoleService roleService;
    @Autowired UserRepository userRepository;
    @Autowired DepartmentRepository departmentRepository;
    @Autowired ChatBotRepository chatBotRepository;
    @Autowired ChatSessionRepository sessionRepository;
    @Autowired ChatMessageRepository messageRepository;
    @Autowired ChatAttachmentRepository attachmentRepository;
    @Autowired com.hnp.privatechatbot.service.AttachmentRetentionService retention;
    @Autowired com.hnp.privatechatbot.service.AppSettingService settings;

    /**
     * Mock the PostgreSQL-specific pgVector JDBC writer because the test suite runs on in-memory H2
     * (which does not support PostgreSQL {@code ::vector} / {@code ::jsonb} casts).
     */
    @MockitoBean PgVectorJdbcChunkStore jdbcChunkStore;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(wac)
                .apply(SecurityMockMvcConfigurers.springSecurity())
                .build();

        when(jdbcChunkStore.getExpectedDimensions()).thenReturn(4);
        doNothing().when(jdbcChunkStore).validateEmbedding(anyList(), anyInt());
        doNothing().when(jdbcChunkStore).upsertPreEmbeddedRows(anyList());
        doNothing().when(jdbcChunkStore).deleteByIds(anyList());
    }

    // ── External pgVector & File Ingestion REST API Security & Lifecycle ──────

    @Test
    void externalApi_withoutOrWithInvalidApiKey_returns401JsonInsteadOfLoginRedirect() throws Exception {
        mockMvc.perform(get("/api/v1/external/health"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.success").value(false));

        mockMvc.perform(get("/api/v1/external/health")
                        .header("Authorization", "Bearer pck_000000000000000000000000_invalidSecret"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.success").value(false));
    }

    @Test
    void externalApi_multipartFileWithPreEmbeddedChunks_returnsId_andDeletesById_andHonorsRevocation() throws Exception {
        ApiKeyService.CreatedApiKey issued = apiKeyService.create(
                "Integration Test OCR Key", "Test pipeline", null, "admin");

        // 1. Health probe via Authorization: Bearer pck_...
        mockMvc.perform(get("/api/v1/external/health")
                        .header("Authorization", "Bearer " + issued.rawToken()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.pgvectorDimensions").value(4));

        // 2. Multipart upload of physical file + pre-embedded chunks JSON
        MockMultipartFile filePart = new MockMultipartFile(
                "file", "external-guide.pdf", "application/pdf", "%PDF-1.7 test content".getBytes(StandardCharsets.UTF_8));
        String payloadJson = """
                {
                  "globalScope": true,
                  "chatbotTags": ["hr"],
                  "chunks": [
                    {
                      "content": "بند اول آیین‌نامه داخلی سازمان",
                      "page": 1,
                      "unitLabel": "صفحه ۱",
                      "embedding": [0.12, -0.34, 0.56, 0.78]
                    }
                  ]
                }
                """;
        MockMultipartFile payloadPart = new MockMultipartFile(
                "payload", "", "application/json", payloadJson.getBytes(StandardCharsets.UTF_8));

        String createBody = mockMvc.perform(multipart("/api/v1/external/documents")
                        .file(filePart)
                        .file(payloadPart)
                        .header("X-API-Key", issued.rawToken()))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.fileStored").value(true))
                .andExpect(jsonPath("$.chunkCount").value(1))
                .andReturn()
                .getResponse()
                .getContentAsString(StandardCharsets.UTF_8);

        JsonNode createdJson = objectMapper.readTree(createBody);
        long docId = createdJson.get("documentId").asLong();
        assertThat(docId).isPositive();

        // 3. Fetch document details by documentId
        mockMvc.perform(get("/api/v1/external/documents/" + docId)
                        .header("Authorization", "apikey " + issued.rawToken()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.documentId").value(docId))
                .andExpect(jsonPath("$.filename").value("external-guide.pdf"));

        // 4. Delete both physical file and pgVector chunks by documentId
        mockMvc.perform(delete("/api/v1/external/documents/" + docId)
                        .header("X-API-Key", issued.rawToken()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.deletedDocumentId").value(docId));

        // 5. Subsequent lookup returns 404 Not Found
        mockMvc.perform(get("/api/v1/external/documents/" + docId)
                        .header("X-API-Key", issued.rawToken()))
                .andExpect(status().isNotFound());

        // 6. Revoking the API key immediately blocks subsequent requests with 401 JSON
        apiKeyService.revoke(issued.id());
        mockMvc.perform(get("/api/v1/external/health")
                        .header("X-API-Key", issued.rawToken()))
                .andExpect(status().isUnauthorized());
    }

    // ── Admin Role Groups, Settings, API Keys & Custom Group Permissions ──────

    @Test
    @WithMockUser(username = "admin", roles = "ADMIN")
    void admin_canAccessRolesApiKeysSettingsAndChatAudit_andCloneGroup() throws Exception {
        mockMvc.perform(get("/admin/roles"))
                .andExpect(status().isOk())
                .andExpect(view().name("admin/roles"));

        mockMvc.perform(get("/admin/api-keys"))
                .andExpect(status().isOk())
                .andExpect(view().name("admin/api-keys"));

        mockMvc.perform(get("/admin/settings"))
                .andExpect(status().isOk())
                .andExpect(view().name("admin/settings"));

        mockMvc.perform(get("/admin/chats"))
                .andExpect(status().isOk())
                .andExpect(view().name("admin/chats"));

        // Update global token settings
        mockMvc.perform(post("/admin/settings/save")
                        .param("globalDailyLimit", "50000")
                        .param("globalMonthlyLimit", "1000000")
                        .with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/admin/settings"));

        // Clone one of the seeded fixed roles
        Role seededUserRole = roleService.findAll().stream()
                .filter(r -> "ROLE_USER".equals(r.getName()))
                .findFirst()
                .orElseThrow();

        mockMvc.perform(post("/admin/roles/clone")
                        .param("sourceRoleId", String.valueOf(seededUserRole.getId()))
                        .param("displayName", "گروه ناظر چت")
                        .param("customCode", "CHAT_AUDITOR")
                        .with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/admin/roles"));

        assertThat(roleService.findAll())
                .anyMatch(r -> "ROLE_CHAT_AUDITOR".equals(r.getName())
                        && r.getPermissions().contains(Permission.CHAT_USE));
    }

    @Test
    @WithMockUser(username = "admin", roles = "ADMIN")
    void auditPageListsARealConversationOutsideTheTransaction() throws Exception {
        Department parent = new Department();
        parent.setName("فناوری");
        parent = departmentRepository.save(parent);
        Department child = new Department();
        child.setName("پشتیبانی");
        child.setParent(parent);
        child = departmentRepository.save(child);

        User speaker = new User();
        speaker.setUsername("audit-speaker");
        speaker.setPassword("hash");
        speaker.setFullName("سخن‌گو");
        speaker = userRepository.save(speaker);

        ChatBot bot = new ChatBot();
        bot.setName("دستیار آزمون");
        bot.setDepartment(child);
        bot = chatBotRepository.save(bot);

        ChatSession session = new ChatSession();
        session.setUser(speaker);
        session.setChatBot(bot);
        session.setTitle("مکالمهٔ قابل نظارت");
        session = sessionRepository.save(session);

        ChatMessage message = new ChatMessage();
        message.setSession(session);
        message.setRole(ChatMessage.Role.USER);
        message.setContent("سلام ناظر");
        messageRepository.save(message);

        mockMvc.perform(get("/admin/chats"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("audit-speaker")))
                .andExpect(content().string(containsString("مکالمهٔ قابل نظارت")))
                .andExpect(content().string(containsString("فناوری")))
                .andExpect(content().string(containsString("پشتیبانی")));

        mockMvc.perform(get("/admin/chats").param("sessionId", session.getId().toString()))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("سلام ناظر")));
    }

    @Test
    @WithMockUser(username = "admin", roles = "ADMIN")
    void attachmentAdminPageShowsTheConversationAndDeleteRemovesTheFile() throws Exception {
        Department department = new Department();
        department.setName("مالی");
        department = departmentRepository.save(department);
        User owner = new User();
        owner.setUsername("file-owner");
        owner.setPassword("hash");
        owner.setFullName("مالک فایل");
        owner = userRepository.save(owner);
        ChatBot bot = new ChatBot();
        bot.setName("دستیار مالی");
        bot.setDepartment(department);
        bot = chatBotRepository.save(bot);
        ChatSession session = new ChatSession();
        session.setUser(owner);
        session.setChatBot(bot);
        session.setTitle("گفتگوی فایل آزمایشی");
        session = sessionRepository.save(session);

        ChatAttachment bound = file("bound-file", "cleanup-probe.xlsx", AttachmentFormat.XLSX, owner, bot);
        bound.setSession(session);
        attachmentRepository.save(bound);
        attachmentRepository.save(file("draft-file", "unsent-probe.txt", AttachmentFormat.TXT, owner, bot));

        mockMvc.perform(get("/admin/attachments"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("cleanup-probe.xlsx")))
                .andExpect(content().string(containsString("file-owner")))
                .andExpect(content().string(containsString("گفتگوی فایل آزمایشی")))
                .andExpect(content().string(containsString("هنوز به گفتگو وصل نشده")))
                .andExpect(content().string(containsString("/admin/chats?sessionId=" + session.getId())));

        mockMvc.perform(post("/admin/attachments/bound-file/delete").with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/admin/attachments"));

        mockMvc.perform(get("/admin/attachments"))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.not(containsString("cleanup-probe.xlsx"))))
                .andExpect(content().string(containsString("unsent-probe.txt")));
    }

    /** Bulk deletion and the retention period need only the attachment permission, not the full administrator role. */
    @Test
    @WithMockUser(username = "cleaner", authorities = {"ROLE_CLEANER", "PERM_ADMIN_MANAGE_ATTACHMENTS"})
    void attachmentManagerDeletesSelectionAndRetentionRemovesOnlyOldFiles() throws Exception {
        Department department = new Department();
        department.setName("Retention department");
        department = departmentRepository.save(department);
        User owner = new User();
        owner.setUsername("retention-owner");
        owner.setPassword("hash");
        owner.setFullName("Retention owner");
        owner = userRepository.save(owner);
        ChatBot bot = new ChatBot();
        bot.setName("Retention bot");
        bot.setDepartment(department);
        bot = chatBotRepository.save(bot);
        for (String id : java.util.List.of("bulk-1", "bulk-2", "keep-new", "old-file")) {
            ChatAttachment row = file(id, id + ".txt", AttachmentFormat.TXT, owner, bot);
            if (id.equals("old-file")) row.setCreatedAt(java.time.LocalDateTime.now().minusDays(8));
            attachmentRepository.save(row);
        }

        mockMvc.perform(post("/admin/attachments/delete").param("ids", "bulk-1,bulk-2,missing").with(csrf()))
                .andExpect(redirectedUrl("/admin/attachments"))
                .andExpect(flash().attributeExists("success", "error"));
        assertThat(attachmentRepository.existsById("bulk-1") || attachmentRepository.existsById("bulk-2")).isFalse();

        // Automatic deletion is off until somebody sets a period.
        assertThat(settings.getAttachmentRetentionDays()).isZero();
        assertThat(retention.purgeExpired()).isZero();
        assertThat(attachmentRepository.existsById("old-file")).isTrue();

        mockMvc.perform(post("/admin/attachments/retention").param("days", "-1").with(csrf()))
                .andExpect(flash().attributeExists("error"));
        assertThat(settings.getAttachmentRetentionDays()).isZero();
        try {
            mockMvc.perform(post("/admin/attachments/retention").param("days", "7").with(csrf()))
                    .andExpect(flash().attributeExists("success"));
            retention.purgeExpired();
            assertThat(attachmentRepository.existsById("old-file")).isFalse();
            assertThat(attachmentRepository.existsById("keep-new")).isTrue();
            mockMvc.perform(get("/admin/attachments")).andExpect(status().isOk())
                    .andExpect(content().string(containsString("data-bulk-item")));
        } finally {
            settings.updateAttachmentRetentionDays(0, "test");
        }
    }

    @Test
    @WithMockUser(username = "alice", roles = "USER")
    void regularUserCannotOpenAttachmentAdmin() throws Exception {
        mockMvc.perform(get("/admin/attachments"))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/admin/attachments/delete").param("ids", "x").with(csrf()))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/admin/attachments/retention").param("days", "1").with(csrf()))
                .andExpect(status().isForbidden());
    }

    @Test
    @WithMockUser(username = "admin", roles = "ADMIN")
    void groupsPageSummarizesFileAccess() throws Exception {
        mockMvc.perform(get("/admin/roles")).andExpect(status().isOk())
                .andExpect(content().string(containsString("fileAccessTable")))
                .andExpect(content().string(containsString("غیرمجاز")));
    }

    private static ChatAttachment file(String id, String name, AttachmentFormat format, User owner, ChatBot bot) {
        ChatAttachment row = new ChatAttachment();
        row.setId(id);
        row.setOwner(owner);
        row.setChatBot(bot);
        row.setDraftKey("aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee");
        row.setDisplayName(name);
        row.setStorageKey("chat-attachments/missing/" + id);
        row.setFormat(format);
        row.setSizeBytes(4096);
        row.setSha256("abc");
        row.setState(AttachmentState.READY);
        return row;
    }

    @Test
    @WithMockUser(username = "auditor", authorities = {"ROLE_CHAT_AUDITOR", "PERM_CHAT_USE", "PERM_ADMIN_AUDIT_CHATS"})
    void customGroupWithAuditPermission_canAccessAdminChats_butDeniedUsersAndApiKeys() throws Exception {
        mockMvc.perform(get("/admin/chats"))
                .andExpect(status().isOk())
                .andExpect(view().name("admin/chats"));

        mockMvc.perform(get("/admin/users"))
                .andExpect(status().isForbidden());

        mockMvc.perform(get("/admin/api-keys"))
                .andExpect(status().isForbidden());
    }
}
