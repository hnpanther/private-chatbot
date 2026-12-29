package com.hnp.privatechatbot.controller;

import com.hnp.privatechatbot.dto.DocumentLimit;
import com.hnp.privatechatbot.entity.*;
import com.hnp.privatechatbot.repository.*;
import com.hnp.privatechatbot.service.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.util.*;

import static org.assertj.core.api.Assertions.*;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Request, review and access through the real security chain, migrations and templates. */
@SpringBootTest(properties = {"app.registration.enabled=true", "spring.jpa.open-in-view=false"})
class RegistrationFlowTest {

    @Autowired WebApplicationContext wac;
    @Autowired RoleRepository roles;
    @Autowired UserRepository users;
    @Autowired UserService userService;
    @Autowired DepartmentRepository departments;
    @Autowired ChatBotRepository bots;
    @Autowired KnowledgeDocumentRepository documents;
    @Autowired ChatbotAccessRepository links;
    @Autowired ChatbotAccessService access;
    @Autowired AccessRequestService requests;
    @Autowired ChatService chat;
    @Autowired AdminService admin;
    @Autowired AppSettingService settings;
    @Autowired KnowledgeDocumentService documentService;

    private MockMvc mvc;
    private String tag;
    private Department unit;
    private ChatBot bot;
    private ChatBot other;
    private User manager;
    private long category;
    private String mobile;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(wac).apply(SecurityMockMvcConfigurers.springSecurity()).build();
        settings.updateOtpWebhookSettings(true, true, "http://127.0.0.1:9/otp", "test-secret-value-0123456789", false, 5, "127.0.0.1", "test");
        tag = UUID.randomUUID().toString().substring(0, 8);
        mobile = "09" + String.format("%09d", Math.abs(UUID.randomUUID().getMostSignificantBits() % 1_000_000_000L));
        unit = department("Tenders " + tag);
        bot = chatBot("مناقصات " + tag, true);
        other = chatBot("Other " + tag, false);
        manager = account("manager-" + tag, "ROLE_USER", null);
        access.saveSettings(bot, List.of(), List.of(manager.getUsername()));
        access.saveCategory(null, "Contracts " + tag);
        category = access.categories().stream().filter(c -> c.name().endsWith(tag)).findFirst().orElseThrow().id();
    }

    @AfterEach
    void closeMobileSignIn() {
        settings.updateOtpWebhookSettings(false, false, "", "", true, 10, "localhost,127.0.0.1", "test");
    }

    @Test
    void aStrangerAsksTheManagerLimitsAndTheAccountUsesOneTimeCodes() throws Exception {
        mvc.perform(get("/login")).andExpect(content().string(containsString("/register")));
        mvc.perform(get("/register")).andExpect(status().isOk())
                .andExpect(content().string(containsString(bot.getName()))).andExpect(content().string(not(containsString(other.getName()))));
        send(bot, mobile).andExpect(flash().attributeExists("successMsg"));
        // The second answer is the same, although nothing is stored.
        send(bot, mobile).andExpect(flash().attributeExists("successMsg"));
        send(other, mobile).andExpect(flash().attributeExists("errorMsg"));
        send(bot, "123").andExpect(flash().attributeExists("errorMsg"));
        assertThat(users.findByMobile(mobile)).isEmpty();

        var waiting = requests.requests(List.of(bot), "PENDING", tag, 0).rows();
        assertThat(waiting).hasSize(1);
        long id = waiting.getFirst().id();
        mvc.perform(get("/admin/access").with(as(manager))).andExpect(status().isOk())
                .andExpect(content().string(containsString(mobile))).andExpect(content().string(containsString("requests/" + id + "/approve")));
        // Limited access needs a category.
        mvc.perform(post("/admin/access/requests/" + id + "/approve").param("allDocuments", "false").with(as(manager)).with(csrf()))
                .andExpect(flash().attributeExists("error"));
        mvc.perform(post("/admin/access/requests/" + id + "/approve").param("allDocuments", "false").param("categoryIds", "" + category)
                .with(as(manager)).with(csrf())).andExpect(flash().attributeExists("success"));

        User person = users.findByMobile(mobile).getFirst();
        assertThat(person.getEffectiveOtpMode()).isEqualTo(OtpMode.ONLY);
        assertThat(person.getDepartments()).isEmpty();
        assertThat(person.getRoles()).extracting(Role::getName).containsExactly("ROLE_USER");
        assertThat(chat.getAccessibleChatBots(person)).extracting(ChatBot::getId).containsExactly(bot.getId());
        assertThat(access.allowedDocuments(person, bot)).isEmpty();
        KnowledgeDocument doc = document(bot);
        assertThat(access.allowedDocuments(person, bot)).isEmpty();
        documentService.setCategories(doc.getId(), List.of(category), manager, false);
        assertThat(access.allowedDocuments(person, bot)).containsExactly(doc.getId());

        // Decided once. The category, chatbot and accounts cannot disappear below the access.
        mvc.perform(post("/admin/access/requests/" + id + "/reject").with(as(manager)).with(csrf())).andExpect(flash().attributeExists("error"));
        assertThatThrownBy(() -> access.deleteCategory(category)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> admin.deleteChatBot(bot.getId())).isInstanceOf(IllegalStateException.class).hasMessageContaining("عضو");
        assertThatThrownBy(() -> userService.deleteUser(manager.getId(), "admin")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> userService.deleteUser(person.getId(), "admin")).isInstanceOf(IllegalStateException.class);

        mvc.perform(get("/admin/access").param("view", "members").with(as(manager))).andExpect(status().isOk())
                .andExpect(content().string(containsString("Contracts " + tag)));
        long member = access.members(List.of(bot), "", 0).rows().getFirst().id();
        mvc.perform(post("/admin/access/members/" + member + "/limit").param("allDocuments", "true").with(as(manager)).with(csrf()))
                .andExpect(flash().attributeExists("success"));
        assertThat(access.allowedDocuments(person, bot)).isNull();
        mvc.perform(post("/admin/access/members/" + member + "/remove").with(as(manager)).with(csrf())).andExpect(flash().attributeExists("success"));
        assertThat(chat.getAccessibleChatBots(person)).isEmpty();
        assertThatThrownBy(() -> chat.prepareStreamingTurn(person, bot.getId(), null, "سلام", false)).isInstanceOf(SecurityException.class);
    }

    @Test
    void singleDocumentsAreGivenToOnePerson() throws Exception {
        User person = account("reader-" + tag, "ROLE_USER", null);
        KnowledgeDocument first = document(bot);
        KnowledgeDocument second = document(bot);
        KnowledgeDocument grouped = document(bot);
        KnowledgeDocument foreign = document(other);
        documentService.setCategories(grouped.getId(), List.of(category), manager, false);

        // The search of the dialog knows only documents of this chatbot.
        mvc.perform(get("/admin/access/documents").param("chatbotId", "" + bot.getId()).param("q", "file-").with(as(manager)))
                .andExpect(status().isOk()).andExpect(content().string(containsString(first.getOriginalFilename())))
                .andExpect(content().string(not(containsString(foreign.getOriginalFilename()))));
        mvc.perform(get("/admin/access/documents").param("chatbotId", "" + other.getId()).with(as(manager))).andExpect(status().isForbidden());

        var add = post("/admin/access/members/add").param("chatbotId", "" + bot.getId()).param("account", person.getUsername()).param("allDocuments", "false");
        mvc.perform(add.param("documentIds", "" + foreign.getId()).with(as(manager)).with(csrf())).andExpect(flash().attributeExists("error"));
        assertThat(chat.getAccessibleChatBots(person)).isEmpty();
        mvc.perform(post("/admin/access/members/add").param("chatbotId", "" + bot.getId()).param("account", person.getUsername())
                .param("allDocuments", "false").param("documentIds", "" + first.getId()).with(as(manager)).with(csrf()))
                .andExpect(flash().attributeExists("success"));
        assertThat(access.allowedDocuments(person, bot)).containsExactly(first.getId());
        mvc.perform(get("/admin/access").param("view", "members").with(as(manager))).andExpect(status().isOk())
                .andExpect(content().string(containsString("data-document=\"" + first.getId() + "\"")));

        // Documents and categories add up.
        long member = access.members(List.of(bot), person.getUsername(), 0).rows().getFirst().id();
        access.changeLimit(manager, member, new DocumentLimit(false, List.of(category), List.of(first.getId(), second.getId())));
        assertThat(access.allowedDocuments(person, bot)).containsExactlyInAnyOrder(first.getId(), second.getId(), grouped.getId());
        access.changeLimit(manager, member, new DocumentLimit(false, null, List.of(first.getId())));
        // A deleted document leaves the person limited to nothing instead of opening everything.
        documents.deleteById(first.getId());
        assertThat(access.allowedDocuments(person, bot)).isEmpty();
        access.changeLimit(manager, member, DocumentLimit.all());
        assertThat(access.allowedDocuments(person, bot)).isNull();
    }

    @Test
    void theSearchForPeopleShowsAManagerOnlyTheOwnDepartments() throws Exception {
        User near = account("near-" + tag, "ROLE_USER", unit);
        User far = account("far-" + tag, "ROLE_USER", department("Far " + tag));
        far.setMobile(mobile);
        users.save(far);
        User disabled = account("off-" + tag, "ROLE_USER", unit);
        disabled.setEnabled(false);
        users.save(disabled);
        User root = users.findByUsername("admin").orElseThrow();
        access.grant(root, bot.getId(), near, DocumentLimit.all());

        assertThat(access.findPeople(manager, bot.getId(), tag)).extracting(ChatbotAccessRepository.Person::username).containsExactly(near.getUsername());
        assertThat(access.findPeople(manager, bot.getId(), tag).getFirst().member()).isTrue();
        assertThat(access.findPeople(manager, bot.getId(), mobile)).isEmpty();
        assertThat(access.findPeople(root, bot.getId(), "name " + tag)).extracting(ChatbotAccessRepository.Person::username)
                .contains(near.getUsername(), far.getUsername()).doesNotContain(disabled.getUsername());
        assertThat(access.findPeople(root, bot.getId(), mobile)).extracting(ChatbotAccessRepository.Person::username).containsExactly(far.getUsername());
        mvc.perform(get("/admin/access/people").param("chatbotId", "" + bot.getId()).param("q", tag).with(as(manager)))
                .andExpect(status().isOk()).andExpect(content().string(not(containsString(mobile))));
        mvc.perform(get("/admin/access/people").param("chatbotId", "" + other.getId()).with(as(manager))).andExpect(status().isForbidden());
        mvc.perform(get("/admin/access/people").param("chatbotId", "" + bot.getId()).with(as(near))).andExpect(status().isForbidden());
    }

    @Test
    void aManagerHasNoPowerOverOtherChatbots() throws Exception {
        User foreign = account("foreign-" + tag, "ROLE_USER", null);
        access.saveSettings(other, List.of(), List.of(foreign.getUsername()));
        send(bot, mobile);
        long id = requests.requests(List.of(bot), "PENDING", "", 0).rows().getFirst().id();

        mvc.perform(get("/admin/access").with(as(foreign))).andExpect(status().isOk()).andExpect(content().string(not(containsString(mobile))));
        mvc.perform(post("/admin/access/requests/" + id + "/approve").param("allDocuments", "true").with(as(foreign)).with(csrf()))
                .andExpect(status().isForbidden());
        mvc.perform(post("/admin/access/members/add").param("allDocuments", "true").param("chatbotId", "" + bot.getId())
                .param("account", foreign.getUsername()).with(as(foreign)).with(csrf())).andExpect(status().isForbidden());
        assertThat(users.findByMobile(mobile)).isEmpty();
        for (String page : List.of("/admin/users", "/admin/chats", "/admin/chatbots", "/admin/settings", "/admin/roles")) {
            mvc.perform(get(page).with(as(manager))).andExpect(status().isForbidden());
        }
        mvc.perform(get("/admin/documents").with(as(manager))).andExpect(status().isOk());
        mvc.perform(get("/admin/access").with(as(account("plain-" + tag, "ROLE_USER", unit)))).andExpect(status().isForbidden());

        KnowledgeDocument foreignFile = document(other);
        assertThatThrownBy(() -> documentService.setCategories(foreignFile.getId(), List.of(category), manager, false))
                .isInstanceOf(SecurityException.class);
        // Only the full administrator renames a category, because it is used by every chatbot.
        mvc.perform(post("/admin/documents/categories/save").param("id", "" + category).param("name", "x y").with(as(manager)).with(csrf()))
                .andExpect(status().isForbidden());
        mvc.perform(get("/admin/documents/categories").with(as(manager))).andExpect(status().isOk());
    }

    @Test
    void existingOrAlreadyApprovedMobileCannotUsePublicRegistrationWhileSignedInUserStillRequestsFurtherBots() {
        User known = account("known-" + tag, "ROLE_USER", null);
        known.setMobile(mobile);
        users.save(known);

        // Public self-registration MUST reject a mobile number already attached to an existing account
        assertThatThrownBy(() -> requests.submit(bot.getId(), "نام دیگر", mobile, "", "10.0.0.1"))
                .isInstanceOf(IllegalArgumentException.class);

        // Signed-in existing user CAN still request a further chatbot via /account/access without changing login/OTP mode
        requests.submit(known, bot.getId(), "نیاز به دسترسی به چت‌بات مناقصات برای بررسی اسناد");
        var request = requests.requests(List.of(bot), "PENDING", "", 0).rows().getFirst();
        assertThat(request.accountName()).contains(known.getUsername());

        known.setEnabled(false);
        users.save(known);
        assertThatThrownBy(() -> requests.approve(manager, request.id(), DocumentLimit.all(), "")).isInstanceOf(IllegalStateException.class);
        known.setEnabled(true);
        users.save(known);
        requests.approve(manager, request.id(), DocumentLimit.all(), "خوش آمدید");
        User after = users.findById(known.getId()).orElseThrow();
        assertThat(after.getEffectiveOtpMode()).isEqualTo(OtpMode.NONE);
        assertThat(after.getFullName()).isEqualTo(known.getFullName());
        assertThat(chat.getAccessibleChatBots(after)).extracting(ChatBot::getId).containsExactly(bot.getId());

        // Even if the user's mobile is later cleared, a previously APPROVED request with that mobile blocks public re-registration
        after.setMobile(null);
        users.save(after);
        assertThatThrownBy(() -> requests.submit(bot.getId(), "درخواست مجدد", mobile, "", "10.0.0.1"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void furtherDepartmentsGiveUseButNotManagement() throws Exception {
        Department second = department("Finance " + tag);
        Department child = department("Finance child " + tag);
        child.setParent(second);
        departments.save(child);
        access.saveSettings(other, List.of(child.getId(), unit.getId()), List.of());
        assertThat(access.departmentsByChatbot().get(other.getId())).containsExactly(child.getId());

        User above = account("above-" + tag, "ROLE_USER", second);
        User deptAdmin = account("dept-" + tag, "ROLE_DEPT_ADMIN", second);
        assertThat(chat.getAccessibleChatBots(above)).extracting(ChatBot::getId).containsExactly(other.getId());
        mvc.perform(get("/chat/" + other.getId()).with(as(above))).andExpect(status().isOk()).andExpect(content().string(containsString(other.getName())));
        KnowledgeDocument doc = document(other);
        assertThatThrownBy(() -> documentService.setCategories(doc.getId(), List.of(category), deptAdmin, false)).isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> admin.deleteDepartment(child.getId())).isInstanceOf(IllegalStateException.class);

        // A limit also applies to somebody whose department already gives access.
        access.grant(users.findByUsername("admin").orElseThrow(), other.getId(), above, new DocumentLimit(false, List.of(category), null));
        assertThat(access.allowedDocuments(above, other)).isEmpty();
        access.saveSettings(other, List.of(), List.of());
        assertThat(chat.getAccessibleChatBots(above)).extracting(ChatBot::getId).containsExactly(other.getId());
    }

    @Test
    void signedInUsersAskOnTheirOwnPage() throws Exception {
        User person = account("person-" + tag, "ROLE_USER", null);
        mvc.perform(get("/account/access").with(as(person))).andExpect(status().isOk()).andExpect(content().string(containsString(bot.getName())));
        mvc.perform(post("/account/access").param("chatbotId", "" + bot.getId())
                .param("note", "درخواست دسترسی برای انجام کارهای روزمره واحد").with(as(person)).with(csrf()))
                .andExpect(flash().attributeExists("successMsg"));
        var request = requests.requests(List.of(bot), "PENDING", "", 0).rows().getFirst();
        requests.reject(manager, request.id(), "واحد دیگر");
        mvc.perform(get("/account/access").with(as(person))).andExpect(content().string(containsString("واحد دیگر")));
        assertThat(chat.getAccessibleChatBots(person)).isEmpty();
    }

    @Test
    void theAdministratorSavesDepartmentsManagersAndTheSwitchInOneForm() throws Exception {
        Department second = department("Second " + tag);
        var form = post("/admin/chatbots/save").param("id", "" + other.getId()).param("name", other.getName()).param("departmentId", "" + unit.getId())
                .param("active", "true").param("withAccess", "true").param("furtherDepartmentIds", "" + second.getId())
                .param("managerNames", manager.getUsername() + "\r\n").param("registrationOpen", "true").param("department.name", "changed")
                .with(user("admin").roles("ADMIN")).with(csrf());
        mvc.perform(form).andExpect(flash().attributeExists("success"));
        assertThat(access.managersByChatbot().get(other.getId())).containsExactly(manager.getUsername());
        assertThat(bots.findById(other.getId()).orElseThrow().isRegistrationOpen()).isTrue();
        assertThat(departments.findById(unit.getId()).orElseThrow().getName()).isEqualTo("Tenders " + tag);
        mvc.perform(get("/admin/chatbots").param("q", tag).with(user("admin").roles("ADMIN"))).andExpect(status().isOk())
                .andExpect(content().string(containsString("data-managers=\"" + manager.getUsername() + "\"")));
        // A form without the section, such as an older script, changes neither.
        admin.saveChatBot(bots.findById(other.getId()).orElseThrow());
        assertThat(access.departmentsByChatbot().get(other.getId())).containsExactly(second.getId());
    }

    @Test
    void theSwitchClosesEveryPageAndRequestOnTheServer() throws Exception {
        ReflectionTestUtils.setField(requests, "enabled", false);
        try {
            mvc.perform(get("/register")).andExpect(status().isNotFound());
            send(bot, mobile).andExpect(status().isNotFound());
            mvc.perform(get("/account/access").with(as(manager))).andExpect(status().isNotFound());
            mvc.perform(get("/login")).andExpect(content().string(not(containsString("/register"))));
        } finally {
            ReflectionTestUtils.setField(requests, "enabled", true);
        }
        // New accounts sign in with a code, so the public form needs that sign-in.
        closeMobileSignIn();
        mvc.perform(get("/register")).andExpect(status().isNotFound());
        assertThat(requests.requests(List.of(bot), "PENDING", "", 0).rows()).isEmpty();
    }

    @Test
    void aFloodIsLimitedPerAddressAndInTotal() {
        for (int i = 0; i < 10; i++) requests.submit(bot.getId(), "نام کامل", "0935000%04d".formatted(i), "", "10.9.9.9");
        assertThatThrownBy(() -> requests.submit(bot.getId(), "نام کامل", mobile, "", "10.9.9.9")).hasMessageContaining("بیش از حد");
        ReflectionTestUtils.setField(requests, "maxPending", 1);
        try {
            assertThatThrownBy(() -> requests.submit(bot.getId(), "نام کامل", mobile, "", "10.9.9.8")).hasMessageContaining("پذیرفته نمی‌شود");
        } finally {
            ReflectionTestUtils.setField(requests, "maxPending", 500);
        }
    }

    private org.springframework.test.web.servlet.ResultActions send(ChatBot target, String number) throws Exception {
        return mvc.perform(post("/register").param("fullName", "متقاضی " + tag)
                .param("email", "applicant-" + tag + "@company.local")
                .param("mobile", number)
                .param("chatbotId", "" + target.getId())
                .param("note", "<b>x</b> معرفی متقاضی و شرح کامل درخواست دسترسی")
                .with(csrf()));
    }

    @Test
    void blockingKeepsTheLimitAndANewLimitDoesNotUnblock() {
        User root = userService.findByUsername("admin");
        User person = account("limited-" + tag, "ROLE_USER", null);
        KnowledgeDocument doc = document(bot);
        document(bot);
        access.grant(root, bot.getId(), person, new DocumentLimit(false, List.of(), List.of(doc.getId())));
        long row = access.members(List.of(bot), person.getUsername(), 0).rows().getFirst().id();

        access.grantByName(root, bot.getId(), person.getUsername(), DocumentLimit.all(), false);
        assertThat(chat.getAccessibleChatBots(person)).isEmpty();
        access.changeLimit(root, row, new DocumentLimit(false, List.of(), List.of(doc.getId())));
        assertThat(chat.getAccessibleChatBots(person)).isEmpty();
        assertThat(access.toggleMemberAccess(root, row)).isTrue();
        assertThat(access.allowedDocuments(person, bot)).containsExactly(doc.getId());
    }

    @Test
    void chatbotFormKeepsTheLimitOfTheOwningDepartmentAndAGroupWithAllDocumentsWins() {
        User root = userService.findByUsername("admin");
        User person = account("unit-" + tag, "ROLE_USER", unit);
        KnowledgeDocument doc = document(bot);
        document(bot);
        access.saveDepartmentAccess(root, bot.getId(), unit.getId(), new DocumentLimit(false, List.of(), List.of(doc.getId())));
        access.saveSettings(bot, List.of(), List.of());
        assertThat(access.allowedDocuments(person, bot)).containsExactly(doc.getId());

        long role = roles.findByName("ROLE_USER").orElseThrow().getId();
        access.saveRoleLimit(root, bot.getId(), role, DocumentLimit.all());
        assertThat(access.allowedDocuments(person, bot)).isNull();
        access.deleteRoleLimit(root, access.roleLimits(List.of(bot), "", 0).rows().getFirst().id());
    }

    /** A background job may save a copy of the document that it read before the audience was restricted. */
    @Test
    void savingAnOlderCopyKeepsTheRestrictedAudience() {
        KnowledgeDocument old = document(bot);
        access.saveDocumentAudience(old.getId(), true, List.of(), List.of(manager.getUsername()));
        old.setChunkCount(3);
        documents.save(old);
        assertThat(documents.findById(old.getId()).orElseThrow().isRestrictedAudience()).isTrue();
        assertThatThrownBy(() -> access.saveDocumentAudience(old.getId(), true, List.of(999_999L), List.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    /** The right to answer tickets of a department opens neither its access page nor its documents. */
    @Test
    void ticketPermissionOpensOnlyTickets() throws Exception {
        Role group = new Role("ROLE_TICKETS_" + tag, "Tickets only");
        group.setPermissions(java.util.EnumSet.of(Permission.CHAT_USE, Permission.DEPT_MANAGE_TICKETS));
        roles.save(group);
        User person = account("tickets-" + tag, "ROLE_USER", unit);
        person.setRoles(new HashSet<>(Set.of(group)));
        users.save(person);

        assertThat(userService.loadUserByUsername(person.getUsername()).getAuthorities()).extracting(Object::toString)
                .doesNotContain("BOT_MANAGER", "BOT_GRANT_MANAGE_RAG");
        assertThat(access.ticketChatBots(person)).extracting(ChatBot::getId).contains(bot.getId());
        assertThat(access.reviewableChatBots(person)).isEmpty();
        mvc.perform(get("/admin/tickets").with(as(person))).andExpect(status().isOk());
        mvc.perform(get("/admin/tickets/999999").with(as(person))).andExpect(status().isNotFound());
        mvc.perform(get("/admin/access").with(as(person))).andExpect(status().isForbidden());
        mvc.perform(get("/admin/documents").with(as(person))).andExpect(status().isForbidden());
    }

    @Test
    void anActionReturnsToTheSearchOfTheSameTabOnly() throws Exception {
        User root = userService.findByUsername("admin");
        access.grant(root, bot.getId(), account("state-" + tag, "ROLE_USER", null), DocumentLimit.all());
        long row = access.members(List.of(bot), tag, 0).rows().getFirst().id();
        mvc.perform(post("/admin/access/members/" + row + "/toggle").param("listState", "?view=members&q=" + tag)
                .with(as(root)).with(csrf())).andExpect(redirectedUrlPattern("/admin/access?*q=" + tag + "*view=members"));
        mvc.perform(post("/admin/access/members/" + row + "/toggle").param("listState", "?view=requests&q=" + tag)
                .with(as(root)).with(csrf())).andExpect(redirectedUrl("/admin/access?view=members"));
    }

    @Test
    void importPermissionAloneOpensTheImportPageButNotTheAccountList() throws Exception {
        Role group = new Role("ROLE_IMPORT_" + tag, "Import only");
        group.setPermissions(java.util.EnumSet.of(Permission.CHAT_USE, Permission.ADMIN_IMPORT_USERS));
        roles.save(group);
        User person = account("import-" + tag, "ROLE_USER", null);
        person.setRoles(new HashSet<>(Set.of(group)));
        users.save(person);
        mvc.perform(get("/admin/users/import").with(as(person))).andExpect(status().isOk())
                .andExpect(content().string(containsString("excelUsersFile")));
        mvc.perform(get("/admin/users").with(as(person))).andExpect(status().isForbidden());
        mvc.perform(multipart("/admin/users/import").file("file", new byte[0]).with(as(person)).with(csrf()))
                .andExpect(redirectedUrl("/admin/users/import"));
    }

    /** The authorities of a real sign-in, including those of a chatbot manager. */
    private RequestPostProcessor as(User person) {
        return user(userService.loadUserByUsername(person.getUsername()));
    }

    private Department department(String name) {
        Department row = new Department();
        row.setName(name);
        return departments.save(row);
    }

    private ChatBot chatBot(String name, boolean open) {
        ChatBot row = new ChatBot();
        row.setName(name);
        row.setDepartment(unit);
        row.setRegistrationOpen(open);
        return bots.save(row);
    }

    private User account(String name, String role, Department department) {
        User row = new User();
        row.setUsername(name);
        row.setPassword("hash");
        row.setFullName("Name " + name);
        row.setRoles(new HashSet<>(Set.of(roles.findByName(role).orElseThrow())));
        row.setDepartments(department == null ? new HashSet<>() : new HashSet<>(Set.of(department)));
        return users.save(row);
    }

    private KnowledgeDocument document(ChatBot target) {
        KnowledgeDocument doc = new KnowledgeDocument();
        doc.setOriginalFilename("file-" + UUID.randomUUID() + ".txt");
        doc.setStoredPath("documents/none/" + UUID.randomUUID());
        doc.setAssignedChatBots(new HashSet<>(Set.of(target)));
        doc.setDepartment(unit);
        return documents.save(doc);
    }
}
