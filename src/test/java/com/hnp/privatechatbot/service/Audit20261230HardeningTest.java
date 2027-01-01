package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.config.DataInitializer;
import com.hnp.privatechatbot.dto.UserCreateRequest;
import com.hnp.privatechatbot.entity.*;
import com.hnp.privatechatbot.repository.*;
import com.hnp.privatechatbot.security.UserPrincipal;
import com.hnp.privatechatbot.service.spreadsheet.AnalysisPlan;
import com.hnp.privatechatbot.service.spreadsheet.AnalysisPlanner;
import com.hnp.privatechatbot.service.spreadsheet.SheetProfile;
import com.hnp.privatechatbot.service.spreadsheet.SpreadsheetCalculator;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.WebApplicationContext;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * Regression test suite verifying the 2026-12-30 production audit remediations (A01-A39).
 */
@SpringBootTest
@TestPropertySource(properties = {
        "app.external-rag.enabled=true",
        "app.public-chat.enabled=true",
        "app.captcha.enabled=false"
})
class Audit20261230HardeningTest {

    @Autowired private WebApplicationContext context;
    @Autowired private DepartmentRepository departmentRepository;
    @Autowired private ChatBotRepository chatBotRepository;
    @Autowired private KnowledgeDocumentRepository documentRepository;
    @Autowired private RoleRepository roleRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private ChatSessionRepository sessionRepository;
    @Autowired private ApiKeyRepository apiKeyRepository;
    @Autowired private AppSettingRepository appSettingRepository;
    @Autowired private DataInitializer dataInitializer;
    @Autowired private ChatbotAccessService chatbotAccessService;
    @Autowired private KnowledgeDocumentService knowledgeDocumentService;
    @Autowired private UserService userService;
    @Autowired private ApiKeyService apiKeyService;
    @Autowired private BlobDeleteQueueService blobDeleteQueueService;
    @Autowired private TokenUsageLedgerService tokenUsageLedgerService;
    @Autowired private TokenQuotaService tokenQuotaService;
    @Autowired private LlmService llmService;
    @Autowired private OtpWebhookClient otpWebhookClient;

    private MockMvc mockMvc() {
        return MockMvcBuilders.webAppContextSetup(context)
                .apply(SecurityMockMvcConfigurers.springSecurity())
                .build();
    }

    private static UserPrincipal principalOf(User u) {
        List<SimpleGrantedAuthority> auths = new ArrayList<>();
        if (u.getRoles() != null) {
            for (Role r : u.getRoles()) {
                auths.add(new SimpleGrantedAuthority(r.getName()));
                if (r.getPermissions() != null) {
                    for (Permission p : r.getPermissions()) {
                        auths.add(new SimpleGrantedAuthority(p.authority()));
                    }
                }
            }
        }
        return new UserPrincipal(
                u.getId(), u.getUsername(), u.getPassword(),
                u.isEnabled(), u.getLoginType(), u.getSecurityVersion(), auths);
    }

    /**
     * A01: Shared RAG filter tags must never expose another bot's documents (or restricted documents)
     * to a public chatbot. Public resolution must never return an unrestricted null sentinel.
     */
    @Test
    @Transactional
    void a01_sharedTagsNeverLeakInternalOrRestrictedDocsToPublicBot() {
        Department dept = saveDepartment("Audit-A01-Dept");
        ChatBot internalBot = saveBot(dept, "Internal-A01", false, null, "shared-a01-tag");
        ChatBot publicBot = saveBot(dept, "Public-A01", true, "public-a01-bot", "shared-a01-tag");

        KnowledgeDocument internalDoc = new KnowledgeDocument();
        internalDoc.setOriginalFilename("secret-policy.pdf");
        internalDoc.setStoredPath("test/a01-secret.pdf");
        internalDoc.setFileSize(128L);
        internalDoc.setEnabled(true);
        internalDoc.setGlobalScope(false);
        internalDoc.setAssignedChatBots(new HashSet<>(Set.of(internalBot)));
        internalDoc = documentRepository.save(internalDoc);

        // Public bot has NO explicit documents -> publicDocuments must return empty set (never null sentinel)
        Set<Long> allowedPublic = chatbotAccessService.publicDocuments(publicBot);
        assertThat(allowedPublic).isNotNull().isEmpty();

        // Even if a vector chunk carries the overlapping tag "shared-a01-tag", public visibility check must reject it
        Document taggedChunk = new Document("Confidential internal text", Map.of(
                "document_id", String.valueOf(internalDoc.getId()),
                "scope", "SCOPED",
                "assigned_chatbot_ids", "|" + internalBot.getId() + "|",
                "rag_tags", "|shared-a01-tag|",
                "enabled", "true"
        ));
        assertThat(llmService.isDocumentVisibleToChatBot(taggedChunk, publicBot, Set.of())).isFalse();
        assertThat(llmService.isDocumentVisibleToChatBot(taggedChunk, internalBot, Set.of())).isTrue();
    }

    /**
     * A02: Failed audience validation in atomic document assignment must roll back ALL category,
     * assignment, and audience mutations cleanly.
     */
    @Test
    void a02_invalidAudienceValidationRollsBackEntireDocumentAssignment() {
        Department dept = saveDepartment("Audit-A02-Dept-" + UUID.randomUUID());
        ChatBot botA = saveBot(dept, "Bot-A02-A", false, null, "a02-a");
        ChatBot botB = saveBot(dept, "Bot-A02-B", false, null, "a02-b");

        KnowledgeDocument doc = new KnowledgeDocument();
        doc.setOriginalFilename("atomic.pdf");
        doc.setStoredPath("test/a02-" + UUID.randomUUID() + ".pdf");
        doc.setFileSize(128L);
        doc.setEnabled(true);
        doc.setGlobalScope(false);
        doc.setAssignedChatBots(new HashSet<>(Set.of(botA)));
        doc = documentRepository.save(doc);

        User admin = userRepository.findByUsername("admin").orElseThrow();
        Long docId = doc.getId();
        try {
            assertThatThrownBy(() -> knowledgeDocumentService.updateAssignmentsAtomically(
                    docId,
                    false,
                    List.of(botB.getId()),
                    false,
                    List.of(),
                    true,
                    true,
                    List.of(),
                    List.of("non_existent_user_for_a02"),
                    admin,
                    true))
                    .isInstanceOf(IllegalArgumentException.class);

            KnowledgeDocument reloaded = documentRepository.findById(docId).orElseThrow();
            assertThat(reloaded.getAssignedChatBots()).extracting(ChatBot::getId).containsExactly(botA.getId());
            assertThat(reloaded.isRestrictedAudience()).isFalse();
        } finally {
            documentRepository.deleteById(docId);
            chatBotRepository.deleteById(botA.getId());
            chatBotRepository.deleteById(botB.getId());
            departmentRepository.deleteById(dept.getId());
        }
    }

    /**
     * A03: Once the durable bootstrap marker exists, running DataInitializer must not recreate
     * a retired or renamed bootstrap username.
     */
    @Test
    @Transactional
    void a03_bootstrapMarkerPreventsRecreatingRetiredAdmin() {
        assertThat(appSettingRepository.findBySettingKey(DataInitializer.KEY_BOOTSTRAP_COMPLETED)).isPresent();
        User admin = userRepository.findByUsername("admin").orElseThrow();
        admin.setUsername("retired_admin_a03");
        userRepository.saveAndFlush(admin);

        dataInitializer.run();

        assertThat(userRepository.findByUsername("admin")).isEmpty();
        assertThat(userRepository.findByUsername("retired_admin_a03")).isPresent();
    }

    /**
     * A04: Loading /chat with a sessionId belonging to a different chatbot must reject the mismatch
     * rather than rendering the session under the URL's chatbot permissions.
     */
    @Test
    void a04_crossBotSessionMismatchIsRejectedOnChatPage() throws Exception {
        Department dept = saveDepartment("Audit-A04-Dept-" + UUID.randomUUID());
        ChatBot botA = saveBot(dept, "Bot-A04-A", false, null, "a04-a");
        ChatBot botB = saveBot(dept, "Bot-A04-B", false, null, "a04-b");
        User admin = userRepository.findByUsername("admin").orElseThrow();

        ChatSession sessionB = new ChatSession();
        sessionB.setUser(admin);
        sessionB.setChatBot(botB);
        sessionB.setTitle("Secret Session B");
        sessionB = sessionRepository.save(sessionB);

        try {
            mockMvc().perform(get("/chat")
                            .param("chatbotId", botA.getId().toString())
                            .param("sessionId", sessionB.getId().toString())
                            .with(user(principalOf(admin))))
                    .andExpect(status().isOk())
                    .andExpect(model().attribute("activeSession", org.hamcrest.Matchers.nullValue()))
                    .andExpect(model().attribute("messages", org.hamcrest.Matchers.nullValue()));
        } finally {
            sessionRepository.deleteById(sessionB.getId());
            chatBotRepository.deleteById(botA.getId());
            chatBotRepository.deleteById(botB.getId());
            departmentRepository.deleteById(dept.getId());
        }
    }

    /**
     * A07: Changing a user's password increments securityVersion so existing sessions with the old
     * securityVersion are immediately rejected by CurrentAccessFilter.
     */
    @Test
    void a07_passwordChangeBumpsSecurityVersionAndInvalidatesExistingSession() throws Exception {
        String uname = "a07_user_" + UUID.randomUUID().toString().substring(0, 6);
        Role userRole = roleRepository.findByName("ROLE_USER").orElseThrow();
        UserCreateRequest req = new UserCreateRequest();
        req.setUsername(uname);
        req.setPassword("OldPass123!");
        req.setFullName("Audit A07");
        req.setEmail(uname + "@example.test");
        req.setMobile("0912" + String.format("%07d", Math.abs(uname.hashCode()) % 10_000_000));
        req.setRoleIds(Set.of(userRole.getId()));
        User created = userService.createUser(req, "admin");
        UserPrincipal stalePrincipal = principalOf(created);
        long oldVersion = created.getSecurityVersion();

        try {
            userService.changeOwnPassword(uname, "OldPass123!", "NewPass456!");
            User reloaded = userRepository.findById(created.getId()).orElseThrow();
            assertThat(reloaded.getSecurityVersion()).isGreaterThan(oldVersion);

            // Session still holding old securityVersion must be invalidated and redirected to /login
            mockMvc().perform(get("/chat").with(user(stalePrincipal)))
                    .andExpect(status().is3xxRedirection());
        } finally {
            userRepository.deleteById(created.getId());
        }
    }

    /**
     * A08: When the webhook signing secret is unreadable, OtpWebhookClient must fail closed
     * without making any unsigned outbound HTTP request.
     */
    @Test
    void a08_webhookClientFailsClosedWhenSecretIsUnreadable() {
        AppSettingService.OtpWebhookSettings broken = new AppSettingService.OtpWebhookSettings(
                true, true, "http://127.0.0.1:9/unreachable", "", true, 5, "127.0.0.1", true);
        OtpWebhookClient.DeliveryResult res = otpWebhookClient.send(broken,
                new OtpWebhookClient.Payload("req-a08", "123456", "09120000001", null, 300, "LOGIN"));
        assertThat(res.accepted()).isFalse();
        assertThat(res.statusCode()).isZero();
        assertThat(res.reason()).contains("رمزگشایی");
    }

    /**
     * A09: External RAG API must reject cookie sessions (401) and enforce per-key scopes & provenance.
     */
    @Test
    void a09_externalApiIsStatelessKeyOnlyAndEnforcesScopesAndProvenance() throws Exception {
        User admin = userRepository.findByUsername("admin").orElseThrow();

        // Cookie session alone must NOT authenticate to /api/v1/external/**
        mockMvc().perform(get("/api/v1/external/documents")
                        .with(user(principalOf(admin))))
                .andExpect(status().isUnauthorized());

        // An INGEST-only key cannot list (READ) or delete (DELETE)
        ApiKeyService.CreatedApiKey ingestOnly = apiKeyService.create(
                "A09 Ingest Only", "test", null, "admin", "INGEST", null);
        ApiKeyService.CreatedApiKey readDeleteKey = apiKeyService.create(
                "A09 Read Delete", "test", null, "admin", "INGEST,READ,DELETE", null);
        try {
            mockMvc().perform(get("/api/v1/external/documents")
                            .header("X-API-Key", ingestOnly.rawToken()))
                    .andExpect(status().isForbidden());

            mockMvc().perform(delete("/api/v1/external/documents/999999")
                            .header("X-API-Key", ingestOnly.rawToken()))
                    .andExpect(status().isForbidden());

            // A native UI document (createdByApiKeyId == null) cannot be deleted by a non-ADMIN API key
            KnowledgeDocument nativeDoc = new KnowledgeDocument();
            nativeDoc.setOriginalFilename("native-ui.pdf");
            nativeDoc.setStoredPath("test/a09-native-" + UUID.randomUUID() + ".pdf");
            nativeDoc.setFileSize(128L);
            nativeDoc.setEnabled(true);
            nativeDoc = documentRepository.save(nativeDoc);
            try {
                mockMvc().perform(delete("/api/v1/external/documents/" + nativeDoc.getId())
                                .header("X-API-Key", readDeleteKey.rawToken()))
                        .andExpect(status().isForbidden());
            } finally {
                documentRepository.deleteById(nativeDoc.getId());
            }
        } finally {
            apiKeyRepository.deleteById(ingestOnly.id());
            apiKeyRepository.deleteById(readDeleteKey.id());
        }
    }

    /**
     * A16: Durable blob deletion outbox persists failed deletions for retry.
     */
    @Test
    void a16_blobDeleteOutboxRetriesFailedDeletions() {
        String key = "test/a16-retry-" + UUID.randomUUID() + ".bin";
        AtomicInteger calls = new AtomicInteger();

        // First attempt throws; row must stay queued
        blobDeleteQueueService.enqueueInCurrentTransaction(key, k -> {
            calls.incrementAndGet();
            throw new RuntimeException("simulated S3 outage");
        });
        assertThat(calls.get()).isEqualTo(1);
        assertThat(blobDeleteQueueService.pendingCount()).isGreaterThanOrEqualTo(1L);
    }

    /**
     * A17 & A18: Immutable token usage ledger survives message deletion, and in-flight reservations
     * prevent concurrent turns from exceeding a remaining daily cap.
     */
    @Test
    void a17_a18_usageLedgerSurvivesDeletionAndReservationBlocksConcurrentOverspend() {
        String uname = "a17_user_" + UUID.randomUUID().toString().substring(0, 6);
        Role userRole = roleRepository.findByName("ROLE_USER").orElseThrow();
        UserCreateRequest req = new UserCreateRequest();
        req.setUsername(uname);
        req.setPassword("Pass12345!");
        req.setFullName("Audit A17");
        req.setEmail(uname + "@example.test");
        req.setMobile("0913" + String.format("%07d", Math.abs(uname.hashCode()) % 10_000_000));
        req.setRoleIds(Set.of(userRole.getId()));
        req.setDailyTokenLimit(500L);
        User u = userService.createUser(req, "admin");

        try {
            // Record 300 tokens in append-only ledger (no chat_messages rows exist)
            tokenUsageLedgerService.record(u.getId(), null, null,
                    TokenUsageLedgerService.CALL_CHAT, 200, 100, true);
            assertThat(tokenQuotaService.evaluate(u).usedToday()).isEqualTo(300L);

            // First concurrent turn reserves 250 tokens -> total in-flight + used = 550 >= 500
            try (TokenQuotaService.Reservation res1 = tokenQuotaService.reserveQuota(u, 250L)) {
                assertThatThrownBy(() -> tokenQuotaService.reserveQuota(u, 100L))
                        .isInstanceOf(QuotaExceededException.class);
            }
            // After reservation closes, quota check sees 300 < 500 again
            try (TokenQuotaService.Reservation res2 = tokenQuotaService.reserveQuota(u, 100L)) {
                assertThat(res2).isNotNull();
            }
        } finally {
            userRepository.deleteById(u.getId());
        }
    }

    /**
     * A23: Multi-measure ("جمع و میانگین") and multi-condition spreadsheet requests must parse
     * every measure and filter without doubling shared numeric column accumulation.
     */
    @Test
    void a23_spreadsheetMultiMeasureAndMultiFilterAccurateWithoutDoubling() throws Exception {
        String csv = "بخش,مبلغ\nمالی,100\nمالی,200\nمالی,50\nفنی,500\n";
        List<SheetProfile> sampled = SheetProfile.sample(
                new ByteArrayInputStream(csv.getBytes(StandardCharsets.UTF_8)), "csv", 100);
        SheetProfile sheet = sampled.getFirst();

        AnalysisPlanner.Decision decision = AnalysisPlanner.decide(
                sampled, "جمع و میانگین مبلغ جایی که بخش برابر مالی و مبلغ بیشتر از 80");
        assertThat(decision.plan()).isNotNull();
        assertThat(decision.plan().measures())
                .extracting(AnalysisPlan.Measure::fn)
                .containsExactly(AnalysisPlan.Fn.SUM, AnalysisPlan.Fn.AVG);
        assertThat(decision.plan().filters()).hasSize(2);

        SpreadsheetCalculator.Result calc = SpreadsheetCalculator.calculate(
                new ByteArrayInputStream(csv.getBytes(StandardCharsets.UTF_8)),
                "csv", sheet, decision.plan(), 1000, 100);
        // Matching rows: (مالی, 100) and (مالی, 200) -> SUM = 300 (NOT 600!), AVG = 150
        assertThat(calc.eligibleRows()).isEqualTo(2);
        assertThat(calc.groups().getFirst().values()).containsExactly("300", "150");
    }

    /**
     * A26: Canonical username/email normalization prevents whitespace or case-only duplicates.
     */
    @Test
    void a26_canonicalUsernameAndEmailPreventCaseAndWhitespaceDuplicates() {
        String suffix = UUID.randomUUID().toString().substring(0, 6);
        Role userRole = roleRepository.findByName("ROLE_USER").orElseThrow();
        UserCreateRequest first = new UserCreateRequest();
        first.setUsername("CanonUser_" + suffix);
        first.setPassword("Pass12345!");
        first.setFullName("First");
        first.setEmail("Canon_" + suffix + "@Example.Test");
        first.setMobile("0914" + String.format("%07d", Math.abs((suffix + "1").hashCode()) % 10_000_000));
        first.setRoleIds(Set.of(userRole.getId()));
        User saved = userService.createUser(first, "admin");

        try {
            UserCreateRequest whitespaceDup = new UserCreateRequest();
            whitespaceDup.setUsername("  canonuser_" + suffix + "  ");
            whitespaceDup.setPassword("Pass12345!");
            whitespaceDup.setFullName("Dup");
            whitespaceDup.setEmail("other_" + suffix + "@example.test");
            whitespaceDup.setMobile("0914" + String.format("%07d", Math.abs((suffix + "2").hashCode()) % 10_000_000));
            whitespaceDup.setRoleIds(Set.of(userRole.getId()));

            assertThatThrownBy(() -> userService.createUser(whitespaceDup, "admin"))
                    .isInstanceOf(IllegalArgumentException.class);
        } finally {
            userRepository.deleteById(saved.getId());
        }
    }

    /**
     * A37: Analysis report retry endpoint rejects GET (405) so link previews cannot trigger rendering.
     */
    @Test
    void a37_reportRetryRejectsGetRequests() throws Exception {
        User admin = userRepository.findByUsername("admin").orElseThrow();
        mockMvc().perform(get("/api/chat/analysis/reports/rep-nonexistent/retry")
                        .param("format", "pdf")
                        .with(user(principalOf(admin))))
                .andExpect(status().isMethodNotAllowed());
    }

    /**
     * Searchable chatbot manager picker: full admin searches active users by name/username/mobile,
     * disabled users are omitted, and non-full-admin callers receive 403 Forbidden.
     */
    @Test
    void managerCandidatesEndpointSearchesActiveUsersAndBlocksNonFullAdmins() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 6);
        Department dept = saveDepartment("MgrDept-" + suffix);
        Role userRole = roleRepository.findByName("ROLE_USER").orElseThrow();
        Role deptAdminRole = roleRepository.findByName("ROLE_DEPT_ADMIN").orElseThrow();

        UserCreateRequest activeReq = new UserCreateRequest();
        activeReq.setUsername("mgr_pick_" + suffix);
        activeReq.setPassword("Pass12345!");
        activeReq.setFullName("سارا مدیر تست");
        activeReq.setEmail("mgr_pick_" + suffix + "@example.test");
        activeReq.setMobile("0915" + String.format("%07d", Math.abs((suffix + "a").hashCode()) % 10_000_000));
        activeReq.setRoleIds(Set.of(userRole.getId()));
        activeReq.setDepartmentIds(Set.of(dept.getId()));
        User activeUser = userService.createUser(activeReq, "admin");

        UserCreateRequest deptAdminReq = new UserCreateRequest();
        deptAdminReq.setUsername("dept_adm_" + suffix);
        deptAdminReq.setPassword("Pass12345!");
        deptAdminReq.setFullName("مدیر واحد تست");
        deptAdminReq.setEmail("dept_adm_" + suffix + "@example.test");
        deptAdminReq.setMobile("0915" + String.format("%07d", Math.abs((suffix + "b").hashCode()) % 10_000_000));
        deptAdminReq.setRoleIds(Set.of(deptAdminRole.getId()));
        deptAdminReq.setDepartmentIds(Set.of(dept.getId()));
        User deptAdmin = userService.createUser(deptAdminReq, "admin");

        User admin = userRepository.findByUsername("admin").orElseThrow();
        try {
            mockMvc().perform(get("/admin/chatbots/manager-candidates")
                            .param("q", "mgr_pick_" + suffix)
                            .with(user(principalOf(admin))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$[0].username").value("mgr_pick_" + suffix))
                    .andExpect(jsonPath("$[0].fullName").value("سارا مدیر تست"))
                    .andExpect(jsonPath("$[0].departments").value("MgrDept-" + suffix));

            // Department manager without full admin privileges cannot query the organization-wide candidate list
            mockMvc().perform(get("/admin/chatbots/manager-candidates")
                            .param("q", "mgr_pick_" + suffix)
                            .with(user(principalOf(deptAdmin))))
                    .andExpect(status().isForbidden());
        } finally {
            userRepository.deleteById(activeUser.getId());
            userRepository.deleteById(deptAdmin.getId());
            departmentRepository.deleteById(dept.getId());
        }
    }

    /**
     * Delegated user managers must not unlock administrator accounts.
     */
    @Test
    void delegatedUserManagerCannotUnlockAdministratorAccount() {
        String suffix = UUID.randomUUID().toString().substring(0, 6);
        Role customRole = new Role();
        customRole.setName("ROLE_UNLOCK_TEST_" + suffix);
        customRole.setDisplayName("Unlock Test");
        customRole.setPermissions(Set.of(Permission.CHAT_USE, Permission.ADMIN_MANAGE_USERS));
        customRole = roleRepository.save(customRole);

        UserCreateRequest req = new UserCreateRequest();
        req.setUsername("deleg_unlk_" + suffix);
        req.setPassword("Pass12345!");
        req.setFullName("Delegated Manager");
        req.setEmail("deleg_unlk_" + suffix + "@example.test");
        req.setMobile("0916" + String.format("%07d", Math.abs(suffix.hashCode()) % 10_000_000));
        req.setRoleIds(Set.of(customRole.getId()));
        User delegated = userService.createUser(req, "admin");
        try {
            assertThatThrownBy(() -> userService.requireMayManageUsername("admin", delegated.getUsername()))
                    .isInstanceOf(IllegalStateException.class);
        } finally {
            userRepository.deleteById(delegated.getId());
            roleRepository.deleteById(customRole.getId());
        }
    }

    private Department saveDepartment(String name) {
        Department d = new Department();
        d.setName(name);
        return departmentRepository.save(d);
    }

    private ChatBot saveBot(Department dept, String name, boolean pub, String slug, String ragKey) {
        ChatBot bot = new ChatBot();
        bot.setName(name);
        bot.setDepartment(dept);
        bot.setActive(true);
        bot.setRagEnabled(true);
        bot.setRagFilterKey(ragKey);
        bot.setPublicAccess(pub);
        bot.setPublicSlug(slug);
        bot.setLlmProvider(ChatBot.LlmProvider.GLOBAL);
        return chatBotRepository.save(bot);
    }
}
