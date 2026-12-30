package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.entity.AttachmentFormat;
import com.hnp.privatechatbot.entity.AttachmentState;
import com.hnp.privatechatbot.entity.ChatAttachment;
import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.entity.ChatSession;
import com.hnp.privatechatbot.entity.Department;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.repository.ChatAttachmentRepository;
import com.hnp.privatechatbot.repository.ChatSessionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Administrators can see which conversation a private file belongs to, and remove the bytes. */
@ExtendWith(MockitoExtension.class)
class ChatAttachmentAdminTest {

    @Mock private ChatAttachmentRepository attachmentRepository;
    @Mock private ChatSessionRepository sessionRepository;
    @Mock private DocumentStorageService storage;
    @Mock private ChatService chatService;
    @Mock private ChatAttachmentExtractionService extraction;

    private ChatAttachmentService service;

    @BeforeEach
    void setUp() {
        service = new ChatAttachmentService(
                attachmentRepository, sessionRepository, storage,
                new ChatAttachmentPolicyService(20_000_000, 50_000_000, 5, 20, 500_000_000, 24),
                chatService, extraction);
    }

    @Test
    void listingKeepsTheConversationAndStillShowsAnUnsentDraft() {
        when(attachmentRepository.searchForAdmin(eq(""), eq(true), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(boundFile(), draftFile())));
        when(attachmentRepository.count()).thenReturn(2L);
        when(attachmentRepository.sumAllBytes()).thenReturn(3000L);

        ChatAttachmentService.AdminAttachmentListing listing = service.listForAdmin(null, 0);

        assertThat(listing.totalFiles()).isEqualTo(2);
        assertThat(listing.rows()).extracting(ChatAttachmentService.AdminAttachmentRow::sessionTitle)
                .containsExactly("پرسش پرسنل", "");
        assertThat(listing.rows().get(0).sessionId()).isEqualTo(25L);
        assertThat(listing.rows().get(0).ownerUsername()).isEqualTo("sara");
        assertThat(listing.rows().get(1).sessionId()).isNull();
        assertThat(listing.totalBytesLabel()).isEqualTo("2 KB");
    }

    @Test
    void adminDeleteRemovesTheStoredBytes() {
        ChatAttachment file = boundFile();
        when(attachmentRepository.findByIdForUpdate("file-1")).thenReturn(Optional.of(file));

        service.deleteByAdmin("file-1", "admin");

        verify(storage).deleteAfterCommit("chat-attachments/a/people.xlsx");
        verify(attachmentRepository).delete(file);
    }

    @Test
    void adminDeleteOfAMissingFileIsRejected() {
        when(attachmentRepository.findByIdForUpdate("missing")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.deleteByAdmin("missing", "admin"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("پیدا نشد");
    }

    private static ChatAttachment boundFile() {
        Department department = new Department();
        department.setName("منابع انسانی");
        ChatBot bot = new ChatBot();
        bot.setName("دستیار منابع انسانی");
        bot.setDepartment(department);
        User owner = new User();
        owner.setUsername("sara");
        owner.setFullName("سارا");
        ChatSession session = new ChatSession();
        session.setId(25L);
        session.setTitle("پرسش پرسنل");
        ChatAttachment file = new ChatAttachment();
        file.setId("file-1");
        file.setDisplayName("people.xlsx");
        file.setStorageKey("chat-attachments/a/people.xlsx");
        file.setOwner(owner);
        file.setChatBot(bot);
        file.setSession(session);
        file.setState(AttachmentState.READY);
        file.setFormat(AttachmentFormat.XLSX);
        file.setSizeBytes(2048);
        file.setCreatedAt(LocalDateTime.of(2026, 12, 15, 8, 0));
        return file;
    }

    private static ChatAttachment draftFile() {
        ChatAttachment file = boundFile();
        file.setId("file-2");
        file.setSession(null);
        file.setSizeBytes(100);
        file.setState(AttachmentState.QUEUED);
        return file;
    }
}
