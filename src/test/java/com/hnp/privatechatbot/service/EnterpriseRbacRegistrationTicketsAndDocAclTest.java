package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.dto.DocumentLimit;
import com.hnp.privatechatbot.dto.UserCreateRequest;
import com.hnp.privatechatbot.entity.*;
import com.hnp.privatechatbot.repository.*;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.WebApplicationContext;

import java.io.ByteArrayOutputStream;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * End-to-end integration tests verifying V16 enterprise RBAC, granular permission DB sync,
 * bulk Excel user import, registration display aliases + required email/note, per-user chatbot
 * access disable overrides, user/role-group/document-level RAG ACL, and support ticketing.
 */
@SpringBootTest
@Transactional
@TestPropertySource(properties = {
        "app.registration.enabled=true"
})
class EnterpriseRbacRegistrationTicketsAndDocAclTest {

    @Autowired private WebApplicationContext context;
    @Autowired private UserService userService;
    @Autowired private UserExcelImportService excelImportService;
    @Autowired private RoleRepository roleRepository;
    @Autowired private DepartmentRepository departmentRepository;
    @Autowired private ChatBotRepository chatBotRepository;
    @Autowired private KnowledgeDocumentRepository documentRepository;
    @Autowired private ChatbotAccessService accessService;
    @Autowired private ChatbotAccessRepository accessRepository;
    @Autowired private AccessRequestService requestService;
    @Autowired private ChatService chatService;
    @Autowired private SupportTicketService ticketService;
    @Autowired private AppSettingService appSettingService;

    private MockMvc mvc() {
        return MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
    }

    @Test
    void allPermissionsExistInAdminRoleAndPassDatabaseConstraint() {
        assertThat(FixedRole.ROLE_ADMIN.getPermissions()).containsExactlyInAnyOrderElementsOf(EnumSet.allOf(Permission.class));

        Role custom = new Role("ROLE_ALL_PERMS_CHECK", "Every permission accepted by V16 CHECK constraint");
        custom.setDisplayName("Check");
        custom.setPermissions(EnumSet.allOf(Permission.class));
        Role saved = roleRepository.saveAndFlush(custom);
        assertThat(saved.getPermissions()).hasSize(Permission.values().length);
    }

    @Test
    void excelUserImportCreatesValidRowsAndEnforcesUniquenessAndPrivilegeHierarchy() throws Exception {
        byte[] template = excelImportService.buildTemplateWorkbook();
        assertThat(template).isNotEmpty();

        Department itDept = saveDept("فناوری تست اکسل", "IT-Excel");
        Role userRole = roleRepository.findByName("ROLE_USER").orElseThrow();
        Role mgrRole = new Role("ROLE_USER_IMPORTER", "Can import standard users only");
        mgrRole.setDisplayName("واردکننده کاربر");
        mgrRole.setPermissions(EnumSet.of(Permission.CHAT_USE, Permission.ADMIN_MANAGE_USERS, Permission.ADMIN_IMPORT_USERS));
        mgrRole = roleRepository.saveAndFlush(mgrRole);

        User importer = createUser("importer_mgr", "مدیر ورود", "importer@corp.local", "09121110000",
                Set.of(mgrRole.getId()), Set.of(itDept.getId()));

        byte[] xlsx = buildWorkbook(List.of(
                new String[]{"username", "full_name", "email", "mobile", "password", "login_type", "otp_mode", "departments", "roles"},
                // Blank username defaults to normalized mobile
                new String[]{"", "کاربر اول اکسل", "excel1@corp.local", "09121110001", "StrongPass1!", "1", "NONE", "IT-Excel", "ROLE_USER"},
                // Duplicate email -> must fail
                new String[]{"excel2", "کاربر تکراری ایمیل", "excel1@corp.local", "09121110002", "StrongPass1!", "1", "NONE", "IT-Excel", "ROLE_USER"},
                // Privilege escalation attempt (non-admin trying to import ROLE_ADMIN) -> must fail
                new String[]{"bad_admin", "ادمین غیرمجاز", "badadmin@corp.local", "09121110003", "StrongPass1!", "1", "NONE", "IT-Excel", "ROLE_ADMIN"}
        ));

        MockMultipartFile file = new MockMultipartFile("file", "users.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", xlsx);
        var report = excelImportService.importUsers(file, importer.getUsername());

        assertThat(report.totalRows()).isEqualTo(3);
        assertThat(report.createdCount()).isEqualTo(1);
        assertThat(report.errors()).hasSize(2);
        User created = userService.findByUsername("09121110001");
        assertThat(created.getEmail()).isEqualTo("excel1@corp.local");
        assertThat(created.getDepartments()).extracting(Department::getId).containsExactly(itDept.getId());
        assertThat(created.getRoles()).extracting(Role::getId).containsExactly(userRole.getId());
    }

    @Test
    void registrationUsesDisplayAliasRequiresEmailAndNoteAndCreatesMobileUsernameOnApproval() throws Exception {
        // Enable OTP mobile login so public registration form opens
        appSettingService.updateOtpWebhookSettings(true, true, "https://sms.company.local/otp", null, false, 10, "sms.company.local", "admin");

        Department dept = saveDept("واحد مناقصات", "Tenders");
        ChatBot bot = saveBot("Internal Secret Tender Bot", dept, true, "دستیار پاسخ‌گویی مناقصات بیرونی");

        // Public /register shows ONLY registrationDisplayTitle, never the internal bot name
        mvc().perform(get("/register"))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("دستیار پاسخ‌گویی مناقصات بیرونی")))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("Internal Secret Tender Bot"))));

        // Missing/invalid email or too-short note must be rejected
        assertThatThrownBy(() -> requestService.submit(bot.getId(), "متقاضی تست", "invalid-email", "09123334455",
                "توضیح کامل درخواست عضویت من برای مناقصات", "127.0.0.1"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> requestService.submit(bot.getId(), "متقاضی تست", "applicant@example.com", "09123334455",
                "کوتاه", "127.0.0.1"))
                .isInstanceOf(IllegalArgumentException.class);

        // Valid request succeeds
        requestService.submit(bot.getId(), "زهرا محمدی", "zahra@company.local", "09123334455",
                "کارشناس مناقصات شرکت پیمانکاری جهت دریافت راهنمای اسناد", "127.0.0.1");

        // Duplicate email with a different mobile must be rejected
        assertThatThrownBy(() -> requestService.submit(bot.getId(), "شخص دیگر", "zahra@company.local", "09129998877",
                "توضیح کامل برای درخواست تکراری ایمیل", "127.0.0.1"))
                .isInstanceOf(IllegalArgumentException.class);

        // Department manager of Tenders reviews and approves the request
        Role deptAdminRole = roleRepository.findByName("ROLE_DEPT_ADMIN").orElseThrow();
        User deptMgr = createUser("tender_mgr", "مدیر مناقصات", "tmgr@company.local", "09120001122",
                Set.of(deptAdminRole.getId()), Set.of(dept.getId()));

        var pending = requestService.requests(List.of(bot), "PENDING", "", 0).rows();
        assertThat(pending).hasSize(1);
        assertThat(pending.getFirst().email()).isEqualTo("zahra@company.local");

        requestService.approve(deptMgr, pending.getFirst().id(), new DocumentLimit(true, List.of(), List.of()), "تأیید شد");

        User registered = userService.findByUsername("09123334455");
        assertThat(registered.getEmail()).isEqualTo("zahra@company.local");
        assertThat(registered.getMobile()).isEqualTo("09123334455");
        assertThat(registered.getOtpMode()).isEqualTo(OtpMode.ONLY);
        assertThat(chatService.getAccessibleChatBots(registered)).extracting(ChatBot::getId).contains(bot.getId());
    }

    @Test
    void multiDepartmentChatbotAndUserDisableOverrideByDepartmentManager() {
        Department primaryDept = saveDept("واحد اصلی", "Primary");
        Department sharedDept = saveDept("واحد همکار", "Shared");
        ChatBot bot = saveBot("چت‌بات مشترک دو واحد", primaryDept, false, null);
        accessService.saveSettings(bot, List.of(sharedDept.getId()), List.of());

        Role userRole = roleRepository.findByName("ROLE_USER").orElseThrow();
        Role deptAdminRole = roleRepository.findByName("ROLE_DEPT_ADMIN").orElseThrow();

        User sharedMember = createUser("shared_user", "عضو واحد همکار", "shared@corp.local", "09125550001",
                Set.of(userRole.getId()), Set.of(sharedDept.getId()));
        User deptMgr = createUser("primary_mgr", "مدیر واحد اصلی", "pmgr@corp.local", "09125550002",
                Set.of(deptAdminRole.getId()), Set.of(primaryDept.getId()));

        // Initially sharedMember can access the multi-department chatbot
        assertThat(chatService.getAccessibleChatBots(sharedMember)).extracting(ChatBot::getId).contains(bot.getId());

        // Department manager disables sharedMember's access to this chatbot
        accessService.grantByName(deptMgr, bot.getId(), sharedMember.getUsername(),
                new DocumentLimit(true, List.of(), List.of()), false);

        // User is now blocked despite still belonging to sharedDept
        assertThat(chatService.getAccessibleChatBots(sharedMember)).extracting(ChatBot::getId).doesNotContain(bot.getId());
        assertThatThrownBy(() -> chatService.createSession(sharedMember, bot.getId()))
                .isInstanceOf(SecurityException.class);

        // Toggle back to enabled restores access
        long memberId = accessService.members(List.of(bot), sharedMember.getUsername(), 0).rows().getFirst().id();
        assertThat(accessService.toggleMemberAccess(deptMgr, memberId)).isTrue();
        assertThat(chatService.getAccessibleChatBots(sharedMember)).extracting(ChatBot::getId).contains(bot.getId());
    }

    @Test
    void documentAclEnforcesPerUserPerGroupAndExclusiveAudienceWhileBypassingAdminAndDeptManager() {
        Department dept = saveDept("واحد حقوقی", "Legal");
        ChatBot bot = saveBot("دستیار حقوقی", dept, false, null);

        KnowledgeDocument doc1 = saveDoc("doc1-public.pdf", bot, dept);
        KnowledgeDocument doc2 = saveDoc("doc2-internal.pdf", bot, dept);
        KnowledgeDocument doc3 = saveDoc("doc3-confidential.pdf", bot, dept);
        KnowledgeDocument doc4 = saveDoc("doc4-public.pdf", bot, dept);

        // Create category "اسناد عمومی" containing doc1 and doc4
        accessService.saveCategory(null, "اسناد عمومی");
        long publicCatId = accessService.categories().stream()
                .filter(c -> c.name().equals("اسناد عمومی")).findFirst().orElseThrow().id();
        accessRepository.replaceDocumentCategories(doc1.getId(), List.of(publicCatId));
        accessRepository.replaceDocumentCategories(doc4.getId(), List.of(publicCatId));

        Role userRole = roleRepository.findByName("ROLE_USER").orElseThrow();
        Role deptAdminRole = roleRepository.findByName("ROLE_DEPT_ADMIN").orElseThrow();
        Role publicReadersGroup = new Role("ROLE_PUBLIC_READERS", "Only general category");
        publicReadersGroup.setDisplayName("خوانندگان عمومی");
        publicReadersGroup.setPermissions(EnumSet.of(Permission.CHAT_USE));
        publicReadersGroup = roleRepository.saveAndFlush(publicReadersGroup);

        User admin = userService.findByUsername("admin");
        User deptMgr = createUser("legal_mgr", "مدیر حقوقی", "lmgr@corp.local", "09126660000",
                Set.of(deptAdminRole.getId()), Set.of(dept.getId()));
        User userA = createUser("user_a", "کاربر الف", "ua@corp.local", "09126660001",
                Set.of(userRole.getId()), Set.of(dept.getId()));
        User userB = createUser("user_b", "کاربر ب", "ub@corp.local", "09126660002",
                Set.of(publicReadersGroup.getId()), Set.of(dept.getId()));
        User userC = createUser("user_c", "کاربر ج", "uc@corp.local", "09126660003",
                Set.of(userRole.getId()), Set.of(dept.getId()));
        User userD = createUser("user_d", "کاربر د", "ud@corp.local", "09126660004",
                Set.of(userRole.getId()), Set.of(dept.getId()));

        // Rule 1: User A can ONLY access doc1 and doc2
        accessService.grant(admin, bot.getId(), userA, new DocumentLimit(false, List.of(), List.of(doc1.getId(), doc2.getId())));

        // Rule 2: Group "ROLE_PUBLIC_READERS" (User B) can ONLY access category "اسناد عمومی" (doc1 & doc4)
        accessService.saveRoleLimit(admin, bot.getId(), publicReadersGroup.getId(),
                new DocumentLimit(false, List.of(publicCatId), List.of()));

        // Rule 3: doc3 is marked restricted_audience = true -> only User C (plus admin & deptMgr) can read it
        accessService.saveDocumentAudience(doc3.getId(), true, List.of(), List.of(userC.getUsername()));

        assertThat(accessService.allowedDocuments(userA, bot)).containsExactlyInAnyOrder(doc1.getId(), doc2.getId());
        assertThat(accessService.allowedDocuments(userB, bot)).containsExactlyInAnyOrder(doc1.getId(), doc4.getId());
        assertThat(accessService.allowedDocuments(userD, bot)).containsExactlyInAnyOrder(doc1.getId(), doc2.getId(), doc4.getId());
        assertThat(accessService.allowedDocuments(userC, bot)).containsExactlyInAnyOrder(doc1.getId(), doc2.getId(), doc3.getId(), doc4.getId());

        // Admin and Department Manager of this chatbot are NEVER restricted
        assertThat(accessService.allowedDocuments(admin, bot)).isNull();
        assertThat(accessService.allowedDocuments(deptMgr, bot)).isNull();

        // Disabling a document immediately removes it from allowedDocuments even when explicitly granted to a user/group
        doc1.setEnabled(false);
        documentRepository.saveAndFlush(doc1);
        assertThat(accessService.allowedDocuments(userA, bot)).containsExactlyInAnyOrder(doc2.getId());
        assertThat(accessService.allowedDocuments(userB, bot)).containsExactlyInAnyOrder(doc4.getId());
        assertThat(accessService.allowedDocuments(userC, bot)).containsExactlyInAnyOrder(doc2.getId(), doc3.getId(), doc4.getId());
    }

    @Test
    @WithMockUser(username = "admin", authorities = {"ROLE_ADMIN", "PERM_TICKET_USE", "PERM_ADMIN_MANAGE_TICKETS"})
    void supportTicketingEndToEndWithChatbotManagerIsolation() throws Exception {
        Department dept1 = saveDept("واحد تیکت ۱", "Tick1");
        Department dept2 = saveDept("واحد تیکت ۲", "Tick2");
        ChatBot bot1 = saveBot("چت‌بات ۱", dept1, false, null);
        ChatBot bot2 = saveBot("چت‌بات ۲", dept2, false, null);

        Role userRole = roleRepository.findByName("ROLE_USER").orElseThrow();
        Role deptAdminRole = roleRepository.findByName("ROLE_DEPT_ADMIN").orElseThrow();

        User endUser = createUser("ticket_user", "کاربر تیکت", "tuser@corp.local", "09127770001",
                Set.of(userRole.getId()), Set.of(dept1.getId()));
        User mgr1 = createUser("ticket_mgr1", "مدیر ۱", "tmgr1@corp.local", "09127770002",
                Set.of(deptAdminRole.getId()), Set.of(dept1.getId()));
        User mgr2 = createUser("ticket_mgr2", "مدیر ۲", "tmgr2@corp.local", "09127770003",
                Set.of(deptAdminRole.getId()), Set.of(dept2.getId()));

        long ticketId = ticketService.createTicket(endUser, bot1.getId(), "درخواست افزودن سند جدید",
                "DOCUMENT", "HIGH", "لطفاً نسخه جدید دستورالعمل مالی را به چت‌بات اضافه کنید.");

        // Manager 1 sees and answers the ticket
        assertThat(ticketService.listAdminTickets(mgr1, "ALL", null, "", 0).rows()).hasSize(1);
        ticketService.replyByStaff(mgr1, ticketId, "سند جدید بارگذاری و ایندکس شد.", "ANSWERED");
        assertThat(ticketService.getUserTicket(endUser, ticketId).summary().status()).isEqualTo("ANSWERED");

        // Manager 2 (unrelated chatbot) cannot view or reply to Bot 1's ticket
        assertThat(ticketService.listAdminTickets(mgr2, "ALL", null, "", 0).rows()).isEmpty();
        assertThatThrownBy(() -> ticketService.getAdminTicket(mgr2, ticketId))
                .isInstanceOf(SecurityException.class);

        // User follow-up re-opens ANSWERED -> OPEN, then user closes it
        ticketService.replyByUser(endUser, ticketId, "سپاسگزارم، بررسی کردم.");
        assertThat(ticketService.getUserTicket(endUser, ticketId).summary().status()).isEqualTo("OPEN");
        ticketService.closeByUser(endUser, ticketId);
        assertThat(ticketService.getUserTicket(endUser, ticketId).summary().status()).isEqualTo("CLOSED");

        // Verify MVC routes render cleanly
        mvc().perform(get("/tickets")).andExpect(status().isOk());
        mvc().perform(get("/admin/tickets")).andExpect(status().isOk());
        mvc().perform(get("/admin/tickets/" + ticketId)).andExpect(status().isOk());
        mvc().perform(post("/admin/tickets/" + ticketId + "/status").with(csrf()).param("status", "IN_PROGRESS"))
                .andExpect(status().is3xxRedirection());
    }

    @Test
    @WithMockUser(username = "admin", authorities = {"ROLE_ADMIN"})
    void unifiedDepartmentAndRoleGroupAccessDefaultsToAllDocsAndSupportsCombinedLimits() throws Exception {
        Department owningDept = saveDept("واحد مالک V17", "OwnerV17");
        Department partnerDept = saveDept("واحد همکار V17", "PartnerV17");
        ChatBot bot = saveBot("چت‌بات جامع V17", owningDept, false, null);

        KnowledgeDocument doc1 = saveDoc("v17-cat-doc1.pdf", bot, owningDept);
        KnowledgeDocument doc2 = saveDoc("v17-cat-doc2.pdf", bot, owningDept);
        KnowledgeDocument doc3 = saveDoc("v17-single-doc3.pdf", bot, owningDept);
        KnowledgeDocument doc4 = saveDoc("v17-hidden-doc4.pdf", bot, owningDept);

        accessService.saveCategory(null, "اسناد بخشنامه V17");
        long catId = accessService.categories().stream()
                .filter(c -> c.name().equals("اسناد بخشنامه V17")).findFirst().orElseThrow().id();
        accessRepository.replaceDocumentCategories(doc1.getId(), List.of(catId));
        accessRepository.replaceDocumentCategories(doc2.getId(), List.of(catId));

        Role userRole = roleRepository.findByName("ROLE_USER").orElseThrow();
        Role deptAdminRole = roleRepository.findByName("ROLE_DEPT_ADMIN").orElseThrow();
        Role externalGroup = new Role("ROLE_EXT_V17", "External group granted chatbot access via V17");
        externalGroup.setDisplayName("گروه همکار بیرونی V17");
        externalGroup.setPermissions(EnumSet.of(Permission.CHAT_USE));
        externalGroup = roleRepository.saveAndFlush(externalGroup);

        User admin = userService.findByUsername("admin");
        User ownerMgr = createUser("owner_mgr_v17", "مدیر مالک V17", "omgr17@corp.local", "09128880001",
                Set.of(deptAdminRole.getId()), Set.of(owningDept.getId()));
        User partnerUser = createUser("partner_user_v17", "کاربر همکار V17", "puser17@corp.local", "09128880002",
                Set.of(userRole.getId()), Set.of(partnerDept.getId()));
        User groupOnlyUser = createUser("group_only_v17", "کاربر گروهی V17", "guser17@corp.local", "09128880003",
                Set.of(externalGroup.getId()), Set.of());

        // 1. Grant partnerDept default access (allDocuments = true) -> sees bot and all documents
        mvc().perform(post("/admin/access/departments/save").with(csrf())
                        .param("chatbotId", String.valueOf(bot.getId()))
                        .param("departmentId", String.valueOf(partnerDept.getId()))
                        .param("allDocuments", "true"))
                .andExpect(status().is3xxRedirection())
                .andExpect(flash().attributeExists("success"));

        assertThat(chatService.getAccessibleChatBots(partnerUser)).extracting(ChatBot::getId).contains(bot.getId());
        assertThat(accessService.allowedDocuments(partnerUser, bot)).isNull();

        // Restrict partnerDept to combination of category (doc1, doc2) + single doc3 -> doc4 excluded
        accessService.saveDepartmentAccess(admin, bot.getId(), partnerDept.getId(),
                new DocumentLimit(false, List.of(catId), List.of(doc3.getId())));
        assertThat(accessService.allowedDocuments(partnerUser, bot))
                .containsExactlyInAnyOrder(doc1.getId(), doc2.getId(), doc3.getId());

        // Owning department manager and admin remain unrestricted
        assertThat(accessService.allowedDocuments(ownerMgr, bot)).isNull();
        assertThat(accessService.allowedDocuments(admin, bot)).isNull();

        // 2. Grant externalGroup access (default allDocuments = true) -> user with NO department gets chatbot + all docs
        assertThat(chatService.getAccessibleChatBots(groupOnlyUser)).extracting(ChatBot::getId).doesNotContain(bot.getId());
        accessService.saveRoleLimit(admin, bot.getId(), externalGroup.getId(), DocumentLimit.all());
        assertThat(chatService.getAccessibleChatBots(groupOnlyUser)).extracting(ChatBot::getId).contains(bot.getId());
        assertThat(accessService.allowedDocuments(groupOnlyUser, bot)).isNull();

        // Restrict externalGroup to combined category + single doc3
        accessService.saveRoleLimit(admin, bot.getId(), externalGroup.getId(),
                new DocumentLimit(false, List.of(catId), List.of(doc3.getId())));
        assertThat(accessService.allowedDocuments(groupOnlyUser, bot))
                .containsExactlyInAnyOrder(doc1.getId(), doc2.getId(), doc3.getId());

        // 3. Departments tab renders saved record and supports deletion
        mvc().perform(get("/admin/access").param("view", "departments"))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("واحد همکار V17")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("v17-single-doc3.pdf")));

        mvc().perform(post("/admin/access/departments/delete").with(csrf())
                        .param("chatbotId", String.valueOf(bot.getId()))
                        .param("departmentId", String.valueOf(partnerDept.getId())))
                .andExpect(status().is3xxRedirection())
                .andExpect(flash().attributeExists("success"));
        assertThat(chatService.getAccessibleChatBots(partnerUser)).extracting(ChatBot::getId).doesNotContain(bot.getId());
    }

    @Test
    @WithMockUser(username = "admin", authorities = {"ROLE_ADMIN"})
    void scopeOptionsEndpointReturnsOnlySelectedChatbotsCategoriesAndDocuments() throws Exception {
        Department deptA = saveDept("واحد الف اسکوپ", "ScopeA");
        Department deptB = saveDept("واحد ب اسکوپ", "ScopeB");
        ChatBot botA = saveBot("چت‌بات الف اسکوپ", deptA, false, null);
        ChatBot botB = saveBot("چت‌بات ب اسکوپ", deptB, false, null);

        KnowledgeDocument docA1 = saveDoc("alpha-manual.pdf", botA, deptA);
        KnowledgeDocument docA2 = saveDoc("alpha-guide.pdf", botA, deptA);
        KnowledgeDocument docB1 = saveDoc("beta-secret.pdf", botB, deptB);

        accessService.saveCategory(null, "دسته الف");
        accessService.saveCategory(null, "دسته ب");
        long catA = accessService.categories().stream().filter(c -> c.name().equals("دسته الف")).findFirst().orElseThrow().id();
        long catB = accessService.categories().stream().filter(c -> c.name().equals("دسته ب")).findFirst().orElseThrow().id();
        accessRepository.replaceDocumentCategories(docA1.getId(), List.of(catA));
        accessRepository.replaceDocumentCategories(docB1.getId(), List.of(catB));

        // Disabled document MUST NOT appear in scope-options or documents search
        KnowledgeDocument disabledDoc = saveDoc("alpha-disabled.pdf", botA, deptA);
        disabledDoc.setEnabled(false);
        documentRepository.saveAndFlush(disabledDoc);

        // Scope options for Bot A MUST return ONLY Cat A (docCount=1) and active alpha docs — never Cat B, beta-secret.pdf, or disabled docs
        mvc().perform(get("/admin/access/scope-options").param("chatbotId", String.valueOf(botA.getId())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.categories.length()").value(1))
                .andExpect(jsonPath("$.categories[0].name").value("دسته الف"))
                .andExpect(jsonPath("$.categories[0].docCount").value(1))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("alpha-manual.pdf")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("alpha-guide.pdf")))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("alpha-disabled.pdf"))))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("دسته ب"))))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("beta-secret.pdf"))));
    }

    @Test
    void pendingRequestBellOfficialCompanyNameAndActivationSmsWebhookWorkEndToEnd() throws Exception {
        // Start a local loopback HTTP webhook to capture activation SMS JSON payloads
        java.util.List<String> capturedBodies = new java.util.concurrent.CopyOnWriteArrayList<>();
        com.sun.net.httpserver.HttpServer webhook = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        webhook.createContext("/webhook/send", exchange -> {
            byte[] body = exchange.getRequestBody().readAllBytes();
            capturedBodies.add(new String(body, java.nio.charset.StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(200, 2);
            exchange.getResponseBody().write("OK".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            exchange.close();
        });
        webhook.start();
        try {
            int port = webhook.getAddress().getPort();
            appSettingService.updateBrand("دستیار هوشمند", "پورتال داخلی", "شرکت تدارکات شرق", null, false, "admin");
            assertThat(appSettingService.brand().companyName()).isEqualTo("شرکت تدارکات شرق");

            appSettingService.updateOtpWebhookSettings(
                    true, true, "http://127.0.0.1:" + port + "/webhook/send",
                    "webhook-secret-123456", false, 5, "127.0.0.1", "admin");

            Department dept1 = saveDept("واحد تدارکات نوتیف", "Notif1");
            Department dept2 = saveDept("واحد نامرتبط نوتیف", "Notif2");
            ChatBot bot1 = saveBot("چت‌بات تدارکات نوتیف", dept1, true, "دستیار تدارکات");

            Role deptAdminRole = roleRepository.findByName("ROLE_DEPT_ADMIN").orElseThrow();
            Role userRole = roleRepository.findByName("ROLE_USER").orElseThrow();
            User mgr1 = createUser("notif_mgr1", "مدیر تدارکات", "nmgr1@corp.local", "09112347601",
                    Set.of(deptAdminRole.getId()), Set.of(dept1.getId()));
            User mgr2 = createUser("notif_mgr2", "مدیر واحد دیگر", "nmgr2@corp.local", "09112347602",
                    Set.of(deptAdminRole.getId()), Set.of(dept2.getId()));
            User plainUser = createUser("notif_plain", "کاربر عادی", "nplain@corp.local", "09112347603",
                    Set.of(userRole.getId()), Set.of(dept1.getId()));

            // Submit 2 registration requests for Bot 1
            requestService.submit(bot1.getId(), "متقاضی اول", "app1@corp.local", "09112347633",
                    "درخواست دسترسی جهت بررسی اسناد تدارکات", "127.0.0.1");
            requestService.submit(bot1.getId(), "متقاضی دوم", "app2@corp.local", "09112347644",
                    "درخواست دسترسی جهت استفاده از چت‌بات تدارکات", "127.0.0.1");

            var asMgr1 = org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors
                    .user(userService.createUserDetailsFromUser(mgr1.getUsername()));
            var asMgr2 = org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors
                    .user(userService.createUserDetailsFromUser(mgr2.getUsername()));
            var asPlain = org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors
                    .user(userService.createUserDetailsFromUser(plainUser.getUsername()));

            // Owning department manager sees the pending request notification bell on /chat (count = 2)
            mvc().perform(get("/chat").with(asMgr1))
                    .andExpect(status().isOk())
                    .andExpect(content().string(org.hamcrest.Matchers.containsString("id=\"pendingRequestsBell\"")))
                    .andExpect(content().string(org.hamcrest.Matchers.containsString("data-pending-requests=\"2\"")));

            // Unrelated manager and regular user do NOT see the pending bell
            mvc().perform(get("/chat").with(asMgr2))
                    .andExpect(status().isOk())
                    .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("id=\"pendingRequestsBell\""))));
            mvc().perform(get("/chat").with(asPlain))
                    .andExpect(status().isOk())
                    .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("id=\"pendingRequestsBell\""))));

            var pending = requestService.requests(List.of(bot1), "PENDING", "", 0).rows();
            assertThat(pending).hasSize(2);

            // 1. Approve first request with notifyBySms=true and blank custom message -> sends default template + companyName
            mvc().perform(post("/admin/access/requests/" + pending.get(0).id() + "/approve")
                            .with(asMgr1).with(csrf())
                            .param("allDocuments", "true")
                            .param("notifyBySms", "true")
                            .param("smsMessage", ""))
                    .andExpect(status().is3xxRedirection())
                    .andExpect(flash().attributeExists("success"));

            assertThat(capturedBodies).hasSize(1);
            assertThat(capturedBodies.get(0))
                    .contains("09112347633")
                    .contains("ACCOUNT_ACTIVATED")
                    .contains("با سلام\\nحساب کاربری شما فعال گردید. با شماره همراه خود میتوانید وارد شوید.\\nشرکت تدارکات شرق");

            // 2. Approve second request with notifyBySms=true and a custom SMS message -> sends exact custom text
            mvc().perform(post("/admin/access/requests/" + pending.get(1).id() + "/approve")
                            .with(asMgr1).with(csrf())
                            .param("allDocuments", "true")
                            .param("notifyBySms", "true")
                            .param("smsMessage", "خوش آمدید! حساب شما توسط مدیر تدارکات تایید شد."))
                    .andExpect(status().is3xxRedirection())
                    .andExpect(flash().attributeExists("success"));

            assertThat(capturedBodies).hasSize(2);
            assertThat(capturedBodies.get(1))
                    .contains("09112347644")
                    .contains("خوش آمدید! حساب شما توسط مدیر تدارکات تایید شد.");
        } finally {
            webhook.stop(0);
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private Department saveDept(String name, String nameEn) {
        Department d = new Department();
        d.setName(name);
        d.setNameEn(nameEn);
        d.setActive(true);
        return departmentRepository.saveAndFlush(d);
    }

    private ChatBot saveBot(String name, Department dept, boolean regOpen, String regTitle) {
        ChatBot b = new ChatBot();
        b.setName(name);
        b.setDepartment(dept);
        b.setActive(true);
        b.setRegistrationOpen(regOpen);
        b.setRegistrationDisplayTitle(regTitle);
        return chatBotRepository.saveAndFlush(b);
    }

    private KnowledgeDocument saveDoc(String filename, ChatBot bot, Department dept) {
        KnowledgeDocument d = new KnowledgeDocument();
        d.setOriginalFilename(filename);
        d.setStoredPath("documents/test/" + filename);
        d.setFileSize(100);
        d.setEnabled(true);
        d.setStatus(KnowledgeDocument.Status.INDEXED);
        d.setDepartment(dept);
        d.setAssignedChatBots(Set.of(bot));
        return documentRepository.saveAndFlush(d);
    }

    private User createUser(String username, String fullName, String email, String mobile,
                            Set<Long> roleIds, Set<Long> deptIds) {
        UserCreateRequest req = new UserCreateRequest();
        req.setUsername(username);
        req.setFullName(fullName);
        req.setEmail(email);
        req.setMobile(mobile);
        req.setPassword("StrongPass123!");
        req.setRoleIds(roleIds);
        req.setDepartmentIds(deptIds);
        return userService.createUser(req);
    }

    private static byte[] buildWorkbook(List<String[]> rows) throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.createSheet("users");
            for (int r = 0; r < rows.size(); r++) {
                Row row = sheet.createRow(r);
                for (int c = 0; c < rows.get(r).length; c++) {
                    row.createCell(c).setCellValue(rows.get(r)[c]);
                }
            }
            wb.write(out);
            return out.toByteArray();
        }
    }
}
