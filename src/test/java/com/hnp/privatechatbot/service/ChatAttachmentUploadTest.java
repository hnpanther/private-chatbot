package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.entity.ChatSession;
import com.hnp.privatechatbot.entity.Role;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.repository.ChatAttachmentRepository;
import com.hnp.privatechatbot.repository.ChatSessionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockMultipartFile;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** A private file may be attached again in a new conversation, but not twice in the same one. */
@ExtendWith(MockitoExtension.class)
class ChatAttachmentUploadTest {

    private static final String DRAFT = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee";

    @Mock private ChatAttachmentRepository attachmentRepository;
    @Mock private ChatSessionRepository sessionRepository;
    @Mock private DocumentStorageService storage;
    @Mock private ChatService chatService;
    @Mock private ChatAttachmentExtractionService extraction;

    private ChatAttachmentService service;
    private User user;
    private ChatBot bot;

    @BeforeEach
    void setUp() {
        service = new ChatAttachmentService(
                attachmentRepository, sessionRepository, storage,
                new ChatAttachmentPolicyService(20_000_000, 50_000_000, 5, 20, 500_000_000, 24),
                chatService, extraction);
        Role admin = new Role();
        admin.setName("ROLE_ADMIN");
        user = new User();
        user.setUsername("admin");
        user.setRoles(Set.of(admin));
        bot = new ChatBot();
        bot.setId(1L);
        when(chatService.getAccessibleChatBots(user)).thenReturn(List.of(bot));
        when(attachmentRepository.findByOwnerAndChatBotAndDraftKeyAndSessionIsNullAndStateInOrderByCreatedAtAsc(
                any(), any(), any(), any())).thenReturn(List.of());
        when(attachmentRepository.sumBytes(any(), any())).thenReturn(0L);
    }

    @Test
    void sameBytesAreAcceptedInANewConversation() throws Exception {
        when(storage.storeChatAttachment(any(), any())).thenReturn(stored());
        when(storage.openStream(any())).thenReturn(
                new java.io.ByteArrayInputStream("سلام".getBytes(StandardCharsets.UTF_8)));
        when(attachmentRepository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        var saved = service.upload(user, 1L, null, DRAFT, file());

        assertThat(saved.getSha256()).isEqualTo("abc");
        assertThat(saved.getSession()).isNull();
        verify(attachmentRepository, never()).existsInSession(any(), any(), any(), any());
    }

    @Test
    void sameBytesAreRejectedInsideTheOpenConversation() throws Exception {
        ChatSession session = new ChatSession();
        session.setId(25L);
        session.setChatBot(bot);
        when(sessionRepository.findByIdAndUser(25L, user)).thenReturn(Optional.of(session));
        when(storage.storeChatAttachment(any(), any())).thenReturn(stored());
        when(attachmentRepository.existsInSession(any(), any(), any(), any())).thenReturn(true);

        assertThatThrownBy(() -> service.upload(user, 1L, 25L, DRAFT, file()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("همین گفتگو");
        verify(storage).deleteQuietly("chat-attachments/a/note.txt");
    }

    private static MockMultipartFile file() {
        return new MockMultipartFile("file", "note.txt", "text/plain", "سلام".getBytes(StandardCharsets.UTF_8));
    }

    private static DocumentStorageService.StoredFile stored() {
        return new DocumentStorageService.StoredFile("note.txt", "chat-attachments/a/note.txt", "txt", 8, "abc");
    }
}
