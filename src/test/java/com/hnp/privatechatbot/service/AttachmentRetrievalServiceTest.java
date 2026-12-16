package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.entity.AttachmentState;
import com.hnp.privatechatbot.entity.ChatAttachment;
import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.entity.ChatSession;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.repository.ChatAttachmentRepository;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionOperations;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A file bound to one conversation cannot be read from another, even for the same owner. */
class AttachmentRetrievalServiceTest {

    @Test
    void fileFromAnotherSessionIsRejected() {
        User user = new User();
        user.setId(1L);
        ChatBot bot = new ChatBot();
        bot.setId(3L);
        ChatSession other = new ChatSession();
        other.setId(9L);
        ChatAttachment file = new ChatAttachment();
        file.setId("file-a");
        file.setOwner(user);
        file.setChatBot(bot);
        file.setSession(other);
        file.setState(AttachmentState.READY);

        ChatAttachmentRepository attachments = mock(ChatAttachmentRepository.class);
        when(attachments.findByOwnerAndIdIn(user, List.of("file-a"))).thenReturn(List.of(file));
        TransactionOperations transactions = new TransactionOperations() {
            @Override
            public <T> T execute(org.springframework.transaction.support.TransactionCallback<T> action) {
                return action.doInTransaction(new SimpleTransactionStatus());
            }
        };
        AttachmentRetrievalService service = new AttachmentRetrievalService(
                attachments, mock(AttachmentCorpus.class), mock(AttachmentVectorSearch.class), transactions);

        assertThatThrownBy(() -> service.retrieve(user, 4L, 3L, List.of("file-a"),
                RetrievalMode.AUTO, "این فایل چیست؟", "این فایل چیست؟", 8_000))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("گفتگوی دیگری");
    }

    @Test
    void combinedModeConflictsWhenOrganizationalRetrievalIsOff() {
        assertThatThrownBy(() -> RetrievalMode.COMBINED.organizational(false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ترکیبی");
    }
}
