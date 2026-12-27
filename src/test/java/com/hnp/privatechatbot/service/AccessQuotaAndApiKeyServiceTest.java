package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.dto.ExternalDocumentIngestRequest;
import com.hnp.privatechatbot.dto.ExternalDocumentIngestResponse;
import com.hnp.privatechatbot.entity.*;
import com.hnp.privatechatbot.repository.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockMultipartFile;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests covering {@link FixedRole}, {@link RoleService} cloning &amp; custom group management,
 * {@link TokenQuotaService} 3-tier token limit resolution, {@link ApiKeyService} SHA-256 credential lifecycle,
 * and {@link ExternalVectorIngestionService} file + pre-computed pgVector embedding ingestion &amp; deletion.
 */
@ExtendWith(MockitoExtension.class)
class AccessQuotaAndApiKeyServiceTest {

    @Mock RoleRepository roleRepository;
    @Mock UserRepository userRepository;
    @Mock ChatMessageRepository chatMessageRepository;
    @Mock AppSettingService appSettingService;
    @Mock ApiKeyRepository apiKeyRepository;
    @Mock KnowledgeDocumentRepository documentRepository;
    @Mock ChatBotRepository chatBotRepository;
    @Mock KnowledgeDocumentService knowledgeDocumentService;
    @Mock PgVectorJdbcChunkStore jdbcChunkStore;

    // ── 1. FixedRole & RoleService Cloning Tests ──────────────────────────────

    @Test
    void fixedRoles_defineExpectedCanonicalPermissions() {
        assertThat(FixedRole.ROLE_ADMIN.getPermissions())
                .containsExactlyInAnyOrder(Permission.values());

        assertThat(FixedRole.ROLE_DEPT_ADMIN.getPermissions())
                .contains(
                        Permission.CHAT_USE,
                        Permission.CHAT_VIEW_CITATIONS,
                        Permission.CHAT_THINKING_TOGGLE,
                        Permission.CHAT_ADVANCED_TOOLS,
                        Permission.DEPT_MANAGE_CHATBOTS,
                        Permission.DEPT_MANAGE_DOCUMENTS,
                        Permission.CHAT_ATTACH_IMAGE,
                        Permission.CHAT_VIEW_IMAGE_THUMBNAIL,
                        Permission.CHAT_DOWNLOAD_IMAGE,
                        Permission.CHAT_VIEW_OCR_TEXT,
                        Permission.CHAT_USE_IMAGE_OCR,
                        Permission.CHAT_USE_IMAGE_VISION)
                .doesNotContain(
                        Permission.ADMIN_ALL_DEPARTMENTS,
                        Permission.ADMIN_MANAGE_USERS,
                        Permission.ADMIN_MANAGE_API_KEYS,
                        Permission.ADMIN_MANAGE_ATTACHMENTS,
                        Permission.ADMIN_REVIEW_FEEDBACK);

        // A regular user can chat, rate replies, and submit support tickets
        assertThat(FixedRole.ROLE_USER.getPermissions())
                .containsExactlyInAnyOrder(Permission.CHAT_USE, Permission.CHAT_FEEDBACK, Permission.TICKET_USE);
    }

    @Test
    void cloneRole_copiesPermissionsAndTokenLimits_andRejectsFixedRoleDeletion() {
        RoleService roleService = new RoleService(roleRepository, userRepository);

        Role deptAdmin = new Role("ROLE_DEPT_ADMIN", "Dept manager");
        deptAdmin.setId(2L);
        deptAdmin.setSystemRole(true);
        deptAdmin.setDailyTokenLimit(50_000L);
        deptAdmin.setMonthlyTokenLimit(1_000_000L);

        when(roleRepository.findById(2L)).thenReturn(Optional.of(deptAdmin));
        when(roleRepository.findByName(anyString())).thenReturn(Optional.empty());
        when(roleRepository.save(any(Role.class))).thenAnswer(inv -> {
            Role r = inv.getArgument(0);
            if (r.getId() == null) {
                r.setId(10L);
            }
            return r;
        });

        Role cloned = roleService.cloneRole(2L, "کارشناس ارشد تحلیل", "SENIOR_ANALYST", "گروه سفارشی");

        assertThat(cloned.getId()).isEqualTo(10L);
        assertThat(cloned.getName()).isEqualTo("ROLE_SENIOR_ANALYST");
        assertThat(cloned.isSystemRole()).isFalse();
        assertThat(cloned.getDailyTokenLimit()).isEqualTo(50_000L);
        assertThat(cloned.getMonthlyTokenLimit()).isEqualTo(1_000_000L);
        assertThat(cloned.getPermissions())
                .containsExactlyInAnyOrderElementsOf(FixedRole.ROLE_DEPT_ADMIN.getPermissions());

        // Built-in fixed roles cannot be deleted
        assertThatThrownBy(() -> roleService.deleteCustomRole(2L))
                .isInstanceOf(IllegalStateException.class);
    }

    // ── 2. 3-Tier Hierarchical Token Quota Tests ──────────────────────────────

    @Test
    void tokenQuotaService_resolvesUserGroupGlobalAndUnlimitedExemption() {
        TokenQuotaService quotaService = new TokenQuotaService(chatMessageRepository, appSettingService);

        Role basicGroup = new Role("ROLE_USER", "Regular User");
        User user = new User();
        user.setId(11L);
        user.setUsername("reza");
        user.setRoles(Set.of(basicGroup));

        // Tier 3: Global fallback when neither User nor Group sets a limit
        when(appSettingService.getGlobalDailyTokenLimit()).thenReturn(10_000L);
        when(appSettingService.getGlobalMonthlyTokenLimit()).thenReturn(200_000L);
        when(chatMessageRepository.sumUserConsumedTokensSince(eq(user), any())).thenReturn(4_000L);

        TokenQuotaService.QuotaSnapshot globalSnap = quotaService.evaluate(user);
        assertThat(globalSnap.effectiveDailyLimit()).isEqualTo(10_000L);
        assertThat(globalSnap.dailySource()).isEqualTo("GLOBAL");
        quotaService.enforceQuota(user); // 4,000 < 10,000 -> allowed

        // Exceeding global limit throws QuotaExceededException
        when(chatMessageRepository.sumUserConsumedTokensSince(eq(user), any())).thenReturn(10_500L);
        assertThatThrownBy(() -> quotaService.enforceQuota(user))
                .isInstanceOf(QuotaExceededException.class);

        // Tier 2: Group limit overrides Global limit
        basicGroup.setDailyTokenLimit(25_000L);
        TokenQuotaService.QuotaSnapshot groupSnap = quotaService.evaluate(user);
        assertThat(groupSnap.effectiveDailyLimit()).isEqualTo(25_000L);
        assertThat(groupSnap.dailySource()).isEqualTo("GROUP");
        quotaService.enforceQuota(user); // 10,500 < 25,000 -> allowed

        // Tier 1: User override takes top precedence
        user.setDailyTokenLimit(8_000L);
        assertThatThrownBy(() -> quotaService.enforceQuota(user))
                .isInstanceOf(QuotaExceededException.class);

        // Explicit -1 on User grants unlimited exemption even when used tokens are high
        user.setDailyTokenLimit(-1L);
        TokenQuotaService.QuotaSnapshot unlimitedSnap = quotaService.evaluate(user);
        assertThat(unlimitedSnap.effectiveDailyLimit()).isEqualTo(0L);
        assertThat(unlimitedSnap.dailySource()).isEqualTo("UNLIMITED_USER");
        quotaService.enforceQuota(user); // allowed
    }

    // ── 3. API Key SHA-256 Lifecycle Tests ────────────────────────────────────

    @Test
    void apiKeyService_issuesSha256HashedToken_andEnforcesToggleExpiryAndRevocation() {
        Map<String, ApiKey> byKeyId = new HashMap<>();
        Map<Long, ApiKey> byId = new HashMap<>();
        AtomicLong seq = new AtomicLong(1L);

        when(apiKeyRepository.save(any(ApiKey.class))).thenAnswer(inv -> {
            ApiKey k = inv.getArgument(0);
            if (k.getId() == null) {
                k.setId(seq.getAndIncrement());
            }
            byKeyId.put(k.getKeyId(), k);
            byId.put(k.getId(), k);
            return k;
        });
        when(apiKeyRepository.findByKeyId(anyString())).thenAnswer(inv -> Optional.ofNullable(byKeyId.get(inv.getArgument(0))));
        when(apiKeyRepository.findById(anyLong())).thenAnswer(inv -> Optional.ofNullable(byId.get(inv.getArgument(0))));

        ApiKeyService apiKeyService = new ApiKeyService(apiKeyRepository);

        ApiKeyService.CreatedApiKey created = apiKeyService.create(
                "OCR Pipeline", "External pgVector sync", LocalDate.now().plusDays(30), "admin");

        assertThat(created.rawToken()).startsWith("pck_" + created.keyId() + "_");
        ApiKey stored = byId.get(created.id());
        // Raw secret must NEVER be stored in plaintext
        assertThat(created.rawToken()).doesNotContain(stored.getSecretHash());
        assertThat(stored.getSecretHash()).hasSize(64); // 256-bit hex SHA-256

        // Valid token authenticates
        assertThat(apiKeyService.authenticate(created.rawToken())).isPresent();
        // Tampered secret fails
        assertThat(apiKeyService.authenticate(created.rawToken() + "tampered")).isEmpty();

        // Toggling off blocks authentication; toggling back on restores it
        apiKeyService.toggleEnabled(created.id());
        assertThat(apiKeyService.authenticate(created.rawToken())).isEmpty();
        apiKeyService.toggleEnabled(created.id());
        assertThat(apiKeyService.authenticate(created.rawToken())).isPresent();

        // Permanent revocation blocks authentication and cannot be re-enabled
        apiKeyService.revoke(created.id());
        assertThat(apiKeyService.authenticate(created.rawToken())).isEmpty();
        assertThatThrownBy(() -> apiKeyService.toggleEnabled(created.id()))
                .isInstanceOf(IllegalStateException.class);
    }

    // ── 4. External File + Pre-Embedded pgVector Ingestion & Deletion Tests ───

    @Test
    void externalVectorIngestionService_storesFileAndPreEmbeddedVectors_andDeletesBothById(@TempDir Path tempDataDir) throws Exception {
        DocumentStorageService storageService = new DocumentStorageService(tempDataDir.toString());
        storageService.initStorageDirectory();

        Map<Long, KnowledgeDocument> docStore = new HashMap<>();
        AtomicLong idSeq = new AtomicLong(100L);
        when(documentRepository.save(any(KnowledgeDocument.class))).thenAnswer(inv -> {
            KnowledgeDocument d = inv.getArgument(0);
            if (d.getId() == null) {
                d.setId(idSeq.getAndIncrement());
            }
            docStore.put(d.getId(), d);
            return d;
        });
        when(documentRepository.findById(anyLong())).thenAnswer(inv -> Optional.ofNullable(docStore.get(inv.getArgument(0))));
        doAnswer(inv -> {
            KnowledgeDocument d = inv.getArgument(0);
            docStore.remove(d.getId());
            return null;
        }).when(documentRepository).delete(any(KnowledgeDocument.class));

        ChatBot hrBot = new ChatBot();
        hrBot.setId(1L);
        hrBot.setName("HR Bot");
        hrBot.setRagFilterKey("hr");
        when(chatBotRepository.findAllById(List.of(1L))).thenReturn(List.of(hrBot));

        ExternalVectorIngestionService service = new ExternalVectorIngestionService(
                documentRepository, chatBotRepository, storageService, knowledgeDocumentService, jdbcChunkStore, (org.springframework.ai.vectorstore.VectorStore) null);

        MockMultipartFile pdfFile = new MockMultipartFile(
                "file", "contract-1405.pdf", "application/pdf", "%PDF-1.7 sample bytes".getBytes(StandardCharsets.UTF_8));

        ExternalDocumentIngestRequest.ChunkPayload c1 = new ExternalDocumentIngestRequest.ChunkPayload();
        c1.setContent("ماده ۱: ساعات کاری موظف");
        c1.setPage(1);
        c1.setUnitLabel("صفحه ۱");
        c1.setEmbedding(List.of(0.11, -0.22, 0.33, 0.44));

        ExternalDocumentIngestRequest.ChunkPayload c2 = new ExternalDocumentIngestRequest.ChunkPayload();
        c2.setContent("ماده ۲: مرخصی استحقاقی");
        c2.setPage(2);
        c2.setUnitLabel("صفحه ۲");
        c2.setEmbedding(List.of(-0.05, 0.18, 0.27, -0.09));

        ExternalDocumentIngestRequest req = new ExternalDocumentIngestRequest();
        req.setGlobalScope(false);
        req.setChatbotIds(List.of(1L));
        req.setChatbotTags(List.of("hr", "legal"));
        req.setChunks(List.of(c1, c2));

        ExternalDocumentIngestResponse res = service.ingest(pdfFile, req, "api-key:OCR");

        assertThat(res.isSuccess()).isTrue();
        assertThat(res.getDocumentId()).isEqualTo(100L);
        assertThat(res.isFileStored()).isTrue();
        assertThat(res.getStatus()).isEqualTo("INDEXED");
        assertThat(res.getChunkCount()).isEqualTo(2);
        assertThat(res.getChunkIds()).hasSize(2);
        assertThat(res.getAssignedChatbotIds()).containsExactly(1L);

        // Verify physical file exists on disk inside tempDataDir
        KnowledgeDocument savedDoc = docStore.get(100L);
        assertThat(storageService.exists(savedDoc.getStoredPath())).isTrue();

        // Verify pre-embedded rows were sent directly to PgVectorJdbcChunkStore
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<PgVectorJdbcChunkStore.VectorRow>> rowsCaptor = ArgumentCaptor.forClass(List.class);
        verify(jdbcChunkStore).upsertPreEmbeddedRows(rowsCaptor.capture());
        List<PgVectorJdbcChunkStore.VectorRow> capturedRows = rowsCaptor.getValue();
        assertThat(capturedRows).hasSize(2);
        assertThat(capturedRows.get(0).metadata())
                .containsEntry("document_id", 100L)
                .containsEntry("source", "contract-1405.pdf")
                .containsEntry("document_scope", "SCOPED")
                .containsEntry("assigned_chatbot_ids", "1");

        // Now delete by documentId -> must delete vector chunks AND remove physical file from disk
        int deletedChunks = service.deleteDocumentById(100L);

        assertThat(deletedChunks).isEqualTo(2);
        verify(jdbcChunkStore).deleteByIds(res.getChunkIds());
        assertThat(storageService.exists(savedDoc.getStoredPath())).isFalse();
        assertThat(docStore).doesNotContainKey(100L);
    }
}
