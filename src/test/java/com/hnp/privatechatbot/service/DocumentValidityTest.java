package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.entity.Department;
import com.hnp.privatechatbot.entity.KnowledgeDocument;
import com.hnp.privatechatbot.entity.KnowledgeDocument.Validity;
import com.hnp.privatechatbot.repository.ChatBotRepository;
import com.hnp.privatechatbot.repository.DepartmentRepository;
import com.hnp.privatechatbot.repository.KnowledgeDocumentRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The automatic comparison of revisions on the migrated schema. Each case uses its own document number. */
@SpringBootTest
@DirtiesContext
class DocumentValidityTest {
    @Autowired DocumentValidityService validity;
    @Autowired KnowledgeDocumentService documents;
    @Autowired DocumentCatalogService catalog;
    @Autowired KnowledgeDocumentRepository repository;
    @Autowired ChatBotRepository bots;
    @Autowired DepartmentRepository departments;

    private ChatBot first;
    private ChatBot second;

    @BeforeEach
    void setUp() {
        Department department = new Department();
        department.setName("IMS " + System.nanoTime());
        departments.save(department);
        first = bot("یک", department);
        second = bot("دو", department);
    }

    private ChatBot bot(String name, Department department) {
        ChatBot bot = new ChatBot();
        bot.setName(name);
        bot.setDepartment(department);
        return bots.save(bot);
    }

    /** Stores an indexed file and its catalog entry. The catalog event compares the revisions, as in production. */
    private long file(String name, ChatBot... assigned) {
        KnowledgeDocument doc = new KnowledgeDocument();
        doc.setOriginalFilename(name);
        doc.setStoredPath("documents/test/" + name);
        doc.setStatus(KnowledgeDocument.Status.INDEXED);
        doc.setGlobalScope(assigned.length == 0);
        doc.setAssignedChatBots(new HashSet<>(Set.of(assigned)));
        repository.save(doc);
        catalog.indexed(doc, List.of());
        return doc.getId();
    }

    private Validity of(long id) {
        return repository.findById(id).orElseThrow().getValidity();
    }

    @Test
    void theNewestRevisionWinsAndDeletionRestoresTheOlderOne() {
        long nine = file("IMS-PR-101-R9.docx");
        assertThat(of(nine)).isEqualTo(Validity.VALID);
        long ten = file("IMS-PR-101-R10.docx");
        long tenPdf = file("IMS-PR-101-R10.pdf");
        assertThat(of(nine)).isEqualTo(Validity.SUPERSEDED);
        assertThat(of(ten)).isEqualTo(Validity.VALID);
        assertThat(of(tenPdf)).isEqualTo(Validity.VALID);

        documents.setEnabled(tenPdf, false, null, true);
        assertThat(of(nine)).isEqualTo(Validity.SUPERSEDED);
        documents.deleteDocument(ten, null, true);
        assertThat(of(nine)).isEqualTo(Validity.VALID);
        documents.setEnabled(tenPdf, true, null, true);
        assertThat(of(nine)).isEqualTo(Validity.SUPERSEDED);
    }

    @Test
    void aRevisionOfAnotherChatbotDoesNotHideTheDocument() {
        long old = file("IMS-PR-102-R1.docx", first, second);
        long narrow = file("IMS-PR-102-R2.docx", first);
        assertThat(of(old)).isEqualTo(Validity.VALID);
        documents.updateAssignments(narrow, false, List.of(first.getId(), second.getId()), null, true);
        assertThat(of(old)).isEqualTo(Validity.SUPERSEDED);
        documents.updateAssignments(narrow, true, List.of(), null, true);
        assertThat(of(old)).isEqualTo(Validity.SUPERSEDED);
    }

    @Test
    void publicChatbotsKeepTheirDocumentWhenTheNewRevisionIsGlobal() {
        first.setPublicAccess(true);
        first.setPublicSlug("p-" + System.nanoTime());
        bots.save(first);
        long old = file("IMS-PR-103-R1.docx", first);
        file("IMS-PR-103-R2.docx");
        assertThat(of(old)).isEqualTo(Validity.VALID);
    }

    @Test
    void aManualChoiceIsNeverOverwritten() {
        long old = file("IMS-PR-104-R1.docx");
        documents.setValidity(old, Validity.VALID, null, true);
        long draft = file("IMS-PR-104-R2.docx");
        assertThat(of(old)).isEqualTo(Validity.VALID);
        documents.setValidity(old, null, null, true);
        assertThat(of(old)).isEqualTo(Validity.SUPERSEDED);
        // A draft does not replace anything until it is released.
        documents.setValidity(draft, Validity.DRAFT, null, true);
        assertThat(of(old)).isEqualTo(Validity.VALID);
        documents.setValidity(draft, Validity.VALID, null, true);
        assertThat(of(old)).isEqualTo(Validity.SUPERSEDED);
    }

    @Test
    void attachmentsTendersAndUnnumberedFilesStayValid() {
        for (String[] pair : new String[][]{
                {"IMS-PR-105-R1 پیوست.docx", "IMS-PR-105-R2.docx"}, {"IMS-PR-106-R1.docx", "IMS-PR-106-R2 ضمیمه.docx"},
                {"TE-03015-Rev01.pdf", "TE-03015-Rev02.pdf"}, {"روش اجرایی خرید ویرایش 1.docx", "روش اجرایی خرید ویرایش 2.docx"},
                {"IMS-PR-107.docx", "IMS-PR-107-R2.docx"}}) {
            long old = file(pair[0]);
            file(pair[1]);
            assertThat(of(old)).as(pair[0]).isEqualTo(Validity.VALID);
        }
    }

    @Test
    void turningTheRuleOffRestoresAutomaticDecisions() {
        long old = file("IMS-PR-108-R1.docx");
        file("IMS-PR-108-R2.docx");
        assertThat(of(old)).isEqualTo(Validity.SUPERSEDED);
        ReflectionTestUtils.setField(validity, "enabled", false);
        try {
            validity.reconcile();
            assertThat(of(old)).isEqualTo(Validity.VALID);
        } finally {
            ReflectionTestUtils.setField(validity, "enabled", true);
        }
    }

    @Test
    void theNewTypesAreSeededAndTheCatalogHidesInvalidFiles() {
        assertThat(catalog.types()).containsKeys("IMS_PROCEDURE", "WORK_INSTRUCTION", "FORM", "MANUAL");
        file("IMS-FR-109-R1.docx", first);
        file("IMS-FR-109-R2.docx", first);
        assertThat(catalog.visible(first.getId(), "FORM", List.of("imsfr109"))).extracting("revision").containsExactly("2");
        assertThat(catalog.visible(first.getId(), "FORM", List.of("imsfr109"), true)).extracting("superseded")
                .containsExactlyInAnyOrder(true, false);
    }

    @Test
    void anAccountWithoutAuthorityCannotChangeTheValidity() {
        long shared = file("IMS-PR-110-R1.docx");
        var actor = new com.hnp.privatechatbot.entity.User();
        actor.setUsername("nobody");
        assertThatThrownBy(() -> documents.setValidity(shared, Validity.DRAFT, actor, false)).isInstanceOf(SecurityException.class);
        assertThat(of(shared)).isEqualTo(Validity.VALID);
    }
}
