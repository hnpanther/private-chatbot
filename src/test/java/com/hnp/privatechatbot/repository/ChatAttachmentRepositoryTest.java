package com.hnp.privatechatbot.repository;

import com.hnp.privatechatbot.entity.AttachmentFormat;
import com.hnp.privatechatbot.entity.AttachmentState;
import com.hnp.privatechatbot.entity.ChatAttachment;
import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.entity.ChatSession;
import com.hnp.privatechatbot.entity.Department;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.service.LlmService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

/** Admin attachment search must accept a blank query and still match a file name. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Transactional
class ChatAttachmentRepositoryTest {

    @MockitoBean LlmService llmService;

    @Autowired ChatAttachmentRepository attachmentRepository;
    @Autowired PasswordEncoder passwordEncoder;
    @PersistenceContext EntityManager em;

    private ChatAttachment bound;
    private ChatAttachment draft;

    @BeforeEach
    void setUp() {
        Department department = new Department();
        department.setName("Attachment Dept");
        em.persist(department);

        ChatBot bot = new ChatBot();
        bot.setName("Attachment Bot");
        bot.setActive(true);
        bot.setDepartment(department);
        em.persist(bot);

        User owner = new User();
        owner.setUsername("attachment_owner");
        owner.setPassword(passwordEncoder.encode("secret"));
        owner.setFullName("Owner Name");
        owner.setEnabled(true);
        em.persist(owner);

        ChatSession session = new ChatSession();
        session.setUser(owner);
        session.setChatBot(bot);
        session.setTitle("Quarterly review");
        session.setCreatedAt(LocalDateTime.now());
        session.setUpdatedAt(LocalDateTime.now());
        em.persist(session);

        bound = file("bound-search", "payroll.xlsx", owner, bot);
        bound.setSession(session);
        em.persist(bound);

        draft = file("draft-search", "notes.txt", owner, bot);
        em.persist(draft);
        em.flush();
    }

    @Test
    void blankQueryReturnsEveryPrivateFile() {
        assertThat(attachmentRepository.searchForAdmin(null, PageRequest.of(0, 20)).getContent())
                .extracting(ChatAttachment::getId)
                .contains("bound-search", "draft-search");
        assertThat(attachmentRepository.searchForAdmin("", PageRequest.of(0, 20)).getContent())
                .extracting(ChatAttachment::getId)
                .contains("bound-search", "draft-search");
    }

    @Test
    void queryMatchesFileNameOwnerAndConversationTitle() {
        assertThat(attachmentRepository.searchForAdmin("payroll", PageRequest.of(0, 20)).getContent())
                .extracting(ChatAttachment::getId)
                .containsExactly("bound-search");
        assertThat(attachmentRepository.searchForAdmin("attachment_owner", PageRequest.of(0, 20)).getTotalElements())
                .isEqualTo(2);
        assertThat(attachmentRepository.searchForAdmin("quarterly", PageRequest.of(0, 20)).getContent())
                .extracting(ChatAttachment::getId)
                .containsExactly("bound-search");
    }

    /** Only the full administrator may see files of a conversation that its owner deleted. */
    @Test
    void archivedConversationsAreLeftOutOnRequest() {
        bound.getSession().setArchivedAt(LocalDateTime.now());
        em.flush();
        assertThat(attachmentRepository.searchForAdmin("", true, PageRequest.of(0, 20)).getContent())
                .extracting(ChatAttachment::getId).contains("bound-search", "draft-search");
        assertThat(attachmentRepository.searchForAdmin("", false, PageRequest.of(0, 20)).getContent())
                .extracting(ChatAttachment::getId).contains("draft-search").doesNotContain("bound-search");
    }

    private static ChatAttachment file(String id, String name, User owner, ChatBot bot) {
        ChatAttachment row = new ChatAttachment();
        row.setId(id);
        row.setOwner(owner);
        row.setChatBot(bot);
        row.setDraftKey("draft-key");
        row.setDisplayName(name);
        row.setStorageKey("chat-attachments/" + id + "/" + name);
        row.setFormat(name.endsWith(".xlsx") ? AttachmentFormat.XLSX : AttachmentFormat.TXT);
        row.setSizeBytes(12);
        row.setSha256("abc");
        row.setState(AttachmentState.READY);
        row.setCreatedAt(LocalDateTime.now());
        row.setUpdatedAt(LocalDateTime.now());
        return row;
    }
}
