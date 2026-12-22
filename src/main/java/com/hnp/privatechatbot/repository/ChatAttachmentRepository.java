package com.hnp.privatechatbot.repository;

import com.hnp.privatechatbot.entity.AttachmentState;
import com.hnp.privatechatbot.entity.ChatAttachment;
import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.entity.ChatSession;
import com.hnp.privatechatbot.entity.User;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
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

    @Query("""
            select a from ChatAttachment a
            where a.owner = :owner and a.session.id = :sessionId and a.state in :states
            order by a.createdAt asc
            """)
    List<ChatAttachment> findReadyInSession(@Param("owner") User owner,
                                            @Param("sessionId") Long sessionId,
                                            @Param("states") Collection<AttachmentState> states);

    List<ChatAttachment> findByOwnerAndIdIn(User owner, Collection<String> ids);

    /** Model name stored on the chatbot that owns this file. Blank when the row is gone. */
    @Query("select a.chatBot.llmModel from ChatAttachment a where a.id = :id")
    Optional<String> findChatBotModel(@Param("id") String id);

    List<ChatAttachment> findByStateOrderByCreatedAtAsc(AttachmentState state);

    List<ChatAttachment> findBySession(ChatSession session);

    @Query("""
            select count(a) from ChatAttachment a
            where a.owner = :owner and a.session = :session and a.state in :states
            """)
    long countActive(@Param("owner") User owner,
                     @Param("session") ChatSession session,
                     @Param("states") Collection<AttachmentState> states);

    /** Same bytes already waiting in this composer, not yet bound to a conversation. */
    @Query("""
            select case when count(a) > 0 then true else false end from ChatAttachment a
            where a.owner = :owner and a.sha256 = :sha256 and a.draftKey = :draftKey
              and a.session is null and a.state in :states
            """)
    boolean existsUnboundDraft(@Param("owner") User owner,
                               @Param("sha256") String sha256,
                               @Param("draftKey") String draftKey,
                               @Param("states") Collection<AttachmentState> states);

    /** Same bytes already attached inside one conversation. Other conversations do not count. */
    @Query("""
            select case when count(a) > 0 then true else false end from ChatAttachment a
            where a.owner = :owner and a.session = :session and a.sha256 = :sha256 and a.state in :states
            """)
    boolean existsInSession(@Param("owner") User owner,
                            @Param("session") ChatSession session,
                            @Param("sha256") String sha256,
                            @Param("states") Collection<AttachmentState> states);

    /** Conversations of this bot that still have a private file, for the session-list marker. */
    @Query("""
            select distinct a.session.id from ChatAttachment a
            where a.owner = :owner and a.chatBot = :chatBot
              and a.session is not null and a.state in :states
            """)
    List<Long> findSessionIdsWithFiles(@Param("owner") User owner,
                                      @Param("chatBot") ChatBot chatBot,
                                      @Param("states") Collection<AttachmentState> states);

    @Query("""
            select coalesce(sum(a.sizeBytes), 0) from ChatAttachment a
            where a.owner = :owner and a.state in :states
            """)
    long sumBytes(@Param("owner") User owner, @Param("states") Collection<AttachmentState> states);

    /**
     * Every private file, newest first. A blank query matches all rows.
     * The search text is cast to string because PostgreSQL binds a null parameter as bytea,
     * and {@code lower(bytea)} then fails even when the administrator opens the unfiltered list.
     */
    @Query("""
            select a from ChatAttachment a
            join a.owner o
            join a.chatBot b
            left join a.session s
            where coalesce(cast(:q as string), '') = ''
               or lower(a.displayName) like lower(concat('%', cast(:q as string), '%'))
               or lower(o.username) like lower(concat('%', cast(:q as string), '%'))
               or lower(o.fullName) like lower(concat('%', cast(:q as string), '%'))
               or lower(b.name) like lower(concat('%', cast(:q as string), '%'))
               or lower(s.title) like lower(concat('%', cast(:q as string), '%'))
            order by a.createdAt desc
            """)
    Page<ChatAttachment> searchForAdmin(@Param("q") String q, Pageable pageable);

    /** Files of every user uploaded before the retention cutoff, oldest first. */
    @Query("select a.id from ChatAttachment a where a.createdAt < :cutoff order by a.createdAt asc")
    List<String> findIdsCreatedBefore(@Param("cutoff") java.time.LocalDateTime cutoff);

    /** Bytes still stored for every user, including drafts that were never sent. */
    @Query("select coalesce(sum(a.sizeBytes), 0) from ChatAttachment a")
    long sumAllBytes();
}
