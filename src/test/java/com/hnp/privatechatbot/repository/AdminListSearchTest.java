package com.hnp.privatechatbot.repository;

import com.hnp.privatechatbot.dto.PageView;
import com.hnp.privatechatbot.entity.*;
import com.hnp.privatechatbot.repository.DocumentFilters.State;
import com.hnp.privatechatbot.service.KnowledgeDocumentService;
import com.hnp.privatechatbot.service.LlmService;
import com.hnp.privatechatbot.service.UserService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** Search, filters, paging and access boundaries of the admin lists that are paged in the database. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Transactional
class AdminListSearchTest {

    private static final PageRequest FIRST = PageRequest.of(0, 25);

    @MockitoBean LlmService llmService;
    @Autowired UserService userService;
    @Autowired KnowledgeDocumentService documentService;
    @Autowired ChatSessionRepository sessions;
    @Autowired MessageFeedbackRepository feedback;
    @Autowired JdbcTemplate db;
    @PersistenceContext EntityManager em;

    private Department finance;
    private Department legal;
    private ChatBot financeBot;
    private ChatBot legalBot;
    private User manager;

    @BeforeEach
    void setUp() {
        finance = department("مالی جستجو");
        legal = department("حقوقی جستجو");
        financeBot = bot("دستیار حسابداری", finance);
        legalBot = bot("دستیار قرارداد", legal);
        Role group = new Role("ROLE_SEARCH_GROUP", "test");
        group.setDisplayName("کارشناسان ارشد");
        em.persist(group);
        manager = user("search_manager", "علی کریمی", finance);
        manager.getRoles().add(group);
        manager.getRoles().add(em.createQuery("from Role where name='ROLE_DEPT_ADMIN'", Role.class).getSingleResult());
        em.flush();
    }

    @Test
    void usersAreFoundByNameGroupAndDepartmentOnlyOnce() {
        manager.getDepartments().add(legal);
        em.flush();
        // Arabic letters in the query, Persian letters in the database.
        assertThat(userService.search("علي كريمي", null, 0).rows()).containsExactly(manager);
        assertThat(userService.search("ارشد کارشناسان", null, 0).rows()).containsExactly(manager);
        assertThat(userService.search("جستجو", null, 0).rows()).containsExactly(manager);
        // An underscore is an ordinary character, not a wildcard.
        assertThat(userService.search("search_manager", null, 0).total()).isEqualTo(1);
        assertThat(userService.search("searchXmanager", null, 0).total()).isZero();
        assertThat(userService.search("search_manager", false, 0).total()).isZero();
        manager.setEnabled(false);
        em.flush();
        assertThat(userService.search("search_manager", false, 0).total()).isEqualTo(1);
    }

    @Test
    void userPagesDoNotRepeatRowsAndTheLastPageIsUsedPastTheEnd() {
        for (int i = 0; i < 30; i++) {
            user("paged_user_%02d".formatted(i), "کاربر", finance);
        }
        em.flush();
        PageView<User> first = userService.search("paged_user", null, 0);
        PageView<User> last = userService.search("paged_user", null, 9);
        assertThat(first.total()).isEqualTo(30);
        assertThat(first.rows()).hasSize(PageView.SIZE).doesNotContainAnyElementsOf(last.rows());
        assertThat(last.page()).isEqualTo(1);
        assertThat(last.rows()).hasSize(5);
    }

    @Test
    void documentsAreFoundByNameTitleAndChatbotAndFilteredByState() {
        KnowledgeDocument report = document("report_1403.pdf", false, KnowledgeDocument.Status.INDEXED, financeBot, legalBot);
        KnowledgeDocument contract = document("scan.pdf", false, KnowledgeDocument.Status.INDEXED, legalBot);
        KnowledgeDocument shared = document("shared.pdf", true, KnowledgeDocument.Status.FAILED);
        contract.setEnabled(false);
        em.flush();
        db.update("""
                INSERT INTO document_metadata(document_id,document_type,document_number,normalized_number,title,subject,
                    revision,summary,keywords,attributes,confidence,source_page)
                VALUES (?,'CONTRACT','CN-77','CN77','قرارداد خدمات','','','','','{}',90,'1')""", contract.getId());
        db.update("INSERT INTO document_jobs(document_id,state,stage) VALUES (?,'RUNNING','EMBEDDING')", report.getId());

        assertThat(find("report_1403", null, State.ALL)).containsExactly(report);
        assertThat(find("report ۱۴۰۳", null, State.ALL)).containsExactly(report);
        assertThat(find("خدمات قرارداد", null, State.ALL)).containsExactly(contract);
        assertThat(find("cn-77", null, State.ALL)).containsExactly(contract);
        assertThat(find("حسابداری", null, State.ALL)).containsExactly(report);
        assertThat(find("pdf", financeBot.getId(), State.ALL)).contains(report, shared).doesNotContain(contract);
        assertThat(find("pdf", null, State.ACTIVE)).containsExactly(report);
        assertThat(find("shared", null, State.FAILED)).containsExactly(shared);
        assertThat(find("pdf", null, State.DISABLED)).containsExactly(contract);
        // Totals ignore the search text.
        assertThat(documentService.countDocuments(null, true)).satisfies(counts -> {
            assertThat(counts.total()).isEqualTo(documentService.listDocumentsForUser(null, true).size());
            assertThat(counts.active()).isEqualTo(1);
        });
    }

    /** The paged query must allow exactly what the unpaged access rule allows. */
    @Test
    void aDepartmentManagerNeverFindsDocumentsOfAnotherDepartment() {
        KnowledgeDocument own = document("own.pdf", false, KnowledgeDocument.Status.INDEXED, financeBot);
        KnowledgeDocument foreign = document("foreign.pdf", false, KnowledgeDocument.Status.INDEXED, legalBot);
        KnowledgeDocument shared = document("shared.pdf", true, KnowledgeDocument.Status.INDEXED);
        KnowledgeDocument uploadedByDepartment = document("dept.pdf", false, KnowledgeDocument.Status.INDEXED, legalBot);
        uploadedByDepartment.setDepartment(finance);
        em.flush();

        List<KnowledgeDocument> found = documentService.searchDocuments(manager, false, "", null, State.ALL, 0).rows();
        assertThat(found).containsExactlyInAnyOrder(own, uploadedByDepartment)
                .containsExactlyInAnyOrderElementsOf(documentService.listDocumentsForUser(manager, false));
        assertThat(documentService.searchDocuments(manager, false, "foreign", legalBot.getId(), State.ALL, 0).total()).isZero();
        assertThat(documentService.findDocuments(manager, false,
                List.of(own.getId(), foreign.getId(), shared.getId()))).containsExactly(own);
        assertThat(documentService.countDocuments(manager, false).total()).isEqualTo(2);

        User nobody = user("search_nobody", "بدون دسترسی");
        nobody.getRoles().add(em.createQuery("from Role where name='ROLE_USER'", Role.class).getSingleResult());
        assertThat(documentService.searchDocuments(nobody, false, "", null, State.ALL, 0).total()).isZero();
    }

    @Test
    void auditSearchStaysInsideThePermittedChatbots() {
        ChatSession own = session("پرسش بودجه", financeBot);
        ChatSession other = session("پرسش بودجه", legalBot);
        em.flush();
        assertThat(sessions.searchForAudit("بودجه", null, null, FIRST)).containsExactlyInAnyOrder(own, other);
        assertThat(sessions.searchForAudit("قرارداد", null, null, FIRST)).containsExactly(other);
        assertThat(sessions.searchForAudit("بودجه", Set.of(financeBot.getId()), null, FIRST)).containsExactly(own);
        assertThat(sessions.searchForAudit("", Set.of(financeBot.getId()), legalBot.getId(), FIRST)).isEmpty();
    }

    @Test
    void feedbackIsFoundByItsText() {
        MessageFeedback row = new MessageFeedback();
        row.setSession(session("گفتگو", financeBot));
        row.setQuestion("سقف تنخواه چقدر است؟");
        row.setAnswer("پاسخ نمونه");
        em.persist(row);
        em.flush();
        assertThat(feedback.searchQueue("تنخواه", false, false, financeBot.getId(), FIRST)).containsExactly(row);
        assertThat(feedback.searchQueue("تنخواه", true, null, null, FIRST)).isEmpty();
        assertThat(feedback.searchQueue("تنخواه", null, null, legalBot.getId(), FIRST)).isEmpty();
    }

    private List<KnowledgeDocument> find(String q, Long botId, State state) {
        return documentService.searchDocuments(null, true, q, botId, state, 0).rows();
    }

    private Department department(String name) {
        Department row = new Department();
        row.setName(name);
        em.persist(row);
        return row;
    }

    private ChatBot bot(String name, Department department) {
        ChatBot row = new ChatBot();
        row.setName(name);
        row.setDepartment(department);
        em.persist(row);
        return row;
    }

    private User user(String username, String fullName, Department... departments) {
        User row = new User();
        row.setUsername(username);
        row.setPassword("not-a-password-hash");
        row.setFullName(fullName);
        row.getDepartments().addAll(List.of(departments));
        em.persist(row);
        return row;
    }

    private ChatSession session(String title, ChatBot bot) {
        ChatSession row = new ChatSession();
        row.setTitle(title);
        row.setUser(manager);
        row.setChatBot(bot);
        em.persist(row);
        return row;
    }

    private KnowledgeDocument document(String name, boolean global, KnowledgeDocument.Status status, ChatBot... bots) {
        KnowledgeDocument row = new KnowledgeDocument();
        row.setOriginalFilename(name);
        row.setStoredPath("documents/test/" + name);
        row.setGlobalScope(global);
        row.setStatus(status);
        row.getAssignedChatBots().addAll(List.of(bots));
        em.persist(row);
        return row;
    }
}
