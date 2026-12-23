package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.entity.*;
import com.hnp.privatechatbot.repository.*;
import com.hnp.privatechatbot.util.TextSearch;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.WebApplicationContext;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Records in use cannot be deleted, and document types are managed without losing documents. */
@SpringBootTest
@Transactional
class DeletionGuardAndDocumentTypeTest {

    @Autowired WebApplicationContext wac;
    @Autowired UserService users;
    @Autowired AdminService admin;
    @Autowired RoleService roles;
    @Autowired DocumentTypeService types;
    @Autowired DocumentCatalogService catalog;
    @Autowired DocumentCatalogRepository catalogRows;
    @Autowired KnowledgeDocumentRepository documents;
    @Autowired JdbcTemplate db;
    @PersistenceContext EntityManager em;

    private MockMvc mvc;
    private Department department;
    private ChatBot bot;
    private User person;
    private KnowledgeDocument document;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(wac).apply(SecurityMockMvcConfigurers.springSecurity()).build();
        department = new Department();
        department.setName("واحد آزمون حذف");
        em.persist(department);
        bot = new ChatBot();
        bot.setName("دستیار آزمون حذف");
        bot.setDepartment(department);
        em.persist(bot);
        person = new User();
        person.setUsername("delete_me");
        person.setPassword("x");
        person.setFullName("کاربر آزمون");
        em.persist(person);
        document = new KnowledgeDocument();
        document.setOriginalFilename("minutes.pdf");
        document.setStoredPath("test/minutes.pdf");
        document.setStatus(KnowledgeDocument.Status.INDEXED);
        document.setGlobalScope(true);
        em.persist(document);
        em.flush();
    }

    @Test
    void unusedUserIsDeletedAndUsedUserIsKeptWithAllConversations() throws Exception {
        ChatSession session = new ChatSession();
        session.setTitle("گفتگو");
        session.setUser(person);
        session.setChatBot(bot);
        em.persist(session);
        em.flush();
        mvc.perform(post("/admin/users/" + person.getId() + "/delete").with(user("admin").roles("ADMIN")).with(csrf()))
                .andExpect(flash().attribute("error", containsString("«delete_me» استفاده شده و قابل حذف نیست. اطلاعات مرتبط: 1 گفتگو")));
        assertThatThrownBy(() -> admin.deleteChatBot(bot.getId())).hasMessageContaining("1 گفتگو");
        assertThat(count("chat_sessions WHERE user_id=" + person.getId())).isEqualTo(1);

        em.remove(session);
        em.flush();
        mvc.perform(post("/admin/users/" + person.getId() + "/delete").with(user("admin").roles("ADMIN")).with(csrf()))
                .andExpect(flash().attributeExists("success"));
        assertThat(count("users WHERE username='delete_me'")).isZero();
        admin.deleteChatBot(bot.getId());
        assertThat(count("chatbots WHERE id=" + bot.getId())).isZero();
    }

    @Test
    void uploadsAndAuditEntriesProtectAUserAndNobodyDeletesTheOwnAccount() {
        document.setUploadedBy("delete_me");
        em.flush();
        assertThatThrownBy(() -> users.deleteUser(person.getId(), "admin")).hasMessageContaining("1 سند بارگذاری‌شده");
        assertThatThrownBy(() -> users.deleteUser(person.getId(), "DELETE_ME")).hasMessageContaining("خودتان");
        Long adminId = users.findByUsername("admin").getId();
        assertThatThrownBy(() -> users.deleteUser(adminId, "delete_me")).hasMessageContaining("مدیر کل");
    }

    @Test
    void chatbotDepartmentAndGroupInUseAreKept() {
        document.setGlobalScope(false);
        document.getAssignedChatBots().add(bot);
        Role group = new Role("ROLE_DELETE_TEST", "test");
        group.setDisplayName("گروه آزمون");
        em.persist(group);
        person.getRoles().add(group);
        person.setDepartments(new java.util.HashSet<>(Set.of(department)));
        em.flush();
        assertThatThrownBy(() -> admin.deleteChatBot(bot.getId())).hasMessageContaining("1 سند متصل");
        assertThatThrownBy(() -> admin.deleteDepartment(department.getId())).hasMessageContaining("1 کاربر، 1 چت‌بات");
        assertThatThrownBy(() -> roles.deleteCustomRole(group.getId())).hasMessageContaining("«گروه آزمون»");
        assertThat(count("user_roles WHERE role_id=" + group.getId())).isEqualTo(1);
        person.getRoles().clear();
        em.flush();
        roles.deleteCustomRole(group.getId());
        assertThat(count("roles WHERE id=" + group.getId())).isZero();
    }

    @Test
    void documentHasSeveralTypesAndATypeInUseIsNotDeleted() throws Exception {
        String minutes = add("صورت‌جلسه");
        review(minutes, "CONTRACT");
        assertThat(catalogRows.visible(1, minutes)).singleElement()
                .satisfies(e -> assertThat(e.types()).containsExactlyInAnyOrder(minutes, "CONTRACT"));
        assertThat(catalogRows.visible(1, "CONTRACT")).hasSize(1);
        assertThat(catalogRows.visible(1, "TENDER")).isEmpty();
        assertThat(documents.findAll(DocumentFilters.text("صورت جلسه"))).containsExactly(document);
        String page = mvc.perform(get("/admin/documents").with(user("admin").roles("ADMIN"))).andReturn().getResponse()
                .getContentAsString();
        assertThat(page).contains("pcb-badge-neutral\">صورت‌جلسه</span>");

        mvc.perform(post("/admin/documents/types/" + minutes + "/delete").with(user("admin").roles("ADMIN")).with(csrf()))
                .andExpect(flash().attribute("error", containsString("«صورت‌جلسه» استفاده شده و قابل حذف نیست. اطلاعات مرتبط: 1 سند")));
        assertThat(types.names()).containsKey(minutes);

        // The main type stays while it is selected, so files of one logical document remain together.
        review("CONTRACT", minutes);
        assertThat(catalogRows.visible(1, minutes).getFirst().type()).isEqualTo(minutes);
        review("CONTRACT");
        assertThat(catalogRows.visible(1, "CONTRACT").getFirst().type()).isEqualTo("CONTRACT");
        types.delete(minutes);
        assertThat(types.names()).doesNotContainKey(minutes);
        assertThat(count("knowledge_documents WHERE id=" + document.getId())).isEqualTo(1);
    }

    @Test
    void reviewNeedsAtLeastOneKnownType() throws Exception {
        assertThatThrownBy(() -> review("UNKNOWN")).isInstanceOf(IllegalArgumentException.class);
        mvc.perform(post("/admin/documents/" + document.getId() + "/catalog").param("number", "").param("title", "x")
                        .param("subject", "").param("revision", "").param("location", "").param("summary", "")
                        .param("keywords", "").param("attributes", "{}").with(user("admin").roles("ADMIN")).with(csrf()))
                .andExpect(flash().attribute("error", containsString("حداقل یک نوع")));
    }

    /** The extraction still recognizes a deleted built-in type, but must not bring it back. */
    @Test
    void automaticExtractionUsesTheGeneralTypeAfterDeletion() {
        types.delete("LETTER");
        document.setOriginalFilename("نامه اداری.pdf");
        catalog.indexed(document, List.of(new org.springframework.ai.document.Document("متن")));
        assertThat(catalogRows.visible(1, "OTHER")).extracting(e -> e.id()).contains(document.getId());
    }

    @Test
    void namesAreUniqueWhateverTheSpelling() {
        assertThatThrownBy(() -> types.save("", "نرم‌افزار")).hasMessageContaining("همین نام");
        assertThatThrownBy(() -> types.save("", " ")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> types.save("OTHER", "عمومی")).hasMessageContaining("عمومی");
        assertThatThrownBy(() -> types.delete("OTHER")).hasMessageContaining("عمومی");
        String code = add("گزارش");
        types.save(code, "گزارش فنی");
        assertThat(types.names()).containsEntry(code, "گزارش فنی");
        // The names in the migration were folded by hand.
        db.query("SELECT name, normalized_name FROM document_types", rs -> {
            assertThat(rs.getString(2)).isEqualTo(TextSearch.compact(rs.getString(1)));
        });
    }

    /** The foreign key covers a document that gets the type while an administrator deletes it. */
    @Test
    void databaseRefusesToDeleteAUsedType() {
        review("CONTRACT");
        assertThatThrownBy(() -> db.update("DELETE FROM document_types WHERE code='CONTRACT'"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void onlyTheFullAdministratorManagesTypes() throws Exception {
        for (var role : List.of("DEPT_ADMIN", "USER")) {
            mvc.perform(get("/admin/documents/types").with(user("x").roles(role))).andExpect(status().isForbidden());
            mvc.perform(post("/admin/documents/types/save").param("name", "نوع تازه").with(user("x").roles(role)).with(csrf()))
                    .andExpect(status().isForbidden());
        }
        mvc.perform(post("/admin/documents/types/save").param("name", "نوع تازه").with(user("admin").roles("ADMIN")).with(csrf()))
                .andExpect(redirectedUrl("/admin/documents/types")).andExpect(flash().attributeExists("success"));
        mvc.perform(get("/admin/documents/types").with(user("admin").roles("ADMIN")))
                .andExpect(content().string(containsString("نوع تازه")));
    }

    private String add(String name) {
        types.save("", name);
        return types.findAll().stream().filter(t -> t.name().equals(name)).findFirst().orElseThrow().code();
    }

    private void review(String... codes) {
        catalog.verify(document.getId(), List.of(codes), "12", "عنوان", "", "", "", "", "", "{}");
    }

    private long count(String from) {
        em.flush();
        return db.queryForObject("SELECT count(*) FROM " + from, Long.class);
    }
}
