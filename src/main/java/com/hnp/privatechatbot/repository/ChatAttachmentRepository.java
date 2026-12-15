package com.hnp.privatechatbot.repository;

import com.hnp.privatechatbot.entity.AttachmentState;
import com.hnp.privatechatbot.entity.ChatAttachment;
import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.entity.ChatSession;
import com.hnp.privatechatbot.entity.User;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

/** Owner-scoped queries for private chat files. */
public interface ChatAttachmentRepository extends JpaRepository<ChatAttachment, String> {

    Optional<ChatAttachment> findByIdAndOwner(String id, User owner);

    List<ChatAttachment> findByOwnerAndChatBotAndDraftKeyAndSessionIsNullAndStateInOrderByCreatedAtAsc(
            User owner, ChatBot chatBot, String draftKey, Collection<AttachmentState> states);

    List<ChatAttachment> findByOwnerAndSessionAndStateInOrderByCreatedAtAsc(
            User owner, ChatSession session, Collection<AttachmentState> states);

    List<ChatAttachment> findByOwnerAndIdIn(User owner, Collection<String> ids);

    List<ChatAttachment> findByStateOrderByCreatedAtAsc(AttachmentState state);

    List<ChatAttachment> findBySession(ChatSession session);

    @Query("""
            select count(a) from ChatAttachment a
            where a.owner = :owner and a.session = :session and a.state in :states
            """)
    long countActive(@Param("owner") User owner,
                     @Param("session") ChatSession session,
                     @Param("states") Collection<AttachmentState> states);

    @Query("""
            select case when count(a) > 0 then true else false end from ChatAttachment a
            where a.owner = :owner and a.sha256 = :sha256 and a.state in :states
            """)
    boolean existsActive(@Param("owner") User owner,
                         @Param("sha256") String sha256,
                         @Param("states") Collection<AttachmentState> states);

    @Query("""
            select coalesce(sum(a.sizeBytes), 0) from ChatAttachment a
            where a.owner = :owner and a.state in :states
            """)
    long sumBytes(@Param("owner") User owner, @Param("states") Collection<AttachmentState> states);
}
