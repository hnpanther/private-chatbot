package com.hnp.privatechatbot.repository;

import com.hnp.privatechatbot.entity.AttachmentState;
import com.hnp.privatechatbot.entity.ChatAttachment;
import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.entity.ChatSession;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.util.TextSearch;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

/** Owner-scoped queries for private chat files. */
public interface ChatAttachmentRepository extends JpaRepository<ChatAttachment, String>,
        JpaSpecificationExecutor<ChatAttachment> {

    /** Owner-scoped lookup excluding attachments that belong to soft-deleted (archived) conversations. */
    @Query("""
            select a from ChatAttachment a
            join fetch a.chatBot b
            left join fetch b.department
            left join a.session s
            where a.id = :id and a.owner = :owner
              and (s is null or s.archivedAt is null)
            """)
    Optional<ChatAttachment> findByIdAndOwner(@Param("id") String id, @Param("owner") User owner);

    List<ChatAttachment> findByOwnerAndChatBotAndDraftKeyAndSessionIsNullAndStateInOrderByCreatedAtAsc(
            User owner, ChatBot chatBot, String draftKey, Collection<AttachmentState> states);

    List<ChatAttachment> findByOwnerAndSessionAndStateInOrderByCreatedAtAsc(
            User owner, ChatSession session, Collection<AttachmentState> states);

    @Query("""
            select a from ChatAttachment a
            where a.owner = :owner and a.session.id = :sessionId and a.session.archivedAt is null and a.state in :states
            order by a.createdAt asc
            """)
    List<ChatAttachment> findReadyInSession(@Param("owner") User owner,
                                            @Param("sessionId") Long sessionId,
                                            @Param("states") Collection<AttachmentState> states);

    @Query("""
            select a from ChatAttachment a
            join fetch a.chatBot b
            left join fetch b.department
            left join a.session s
            where a.owner = :owner and a.id in :ids
              and (s is null or s.archivedAt is null)
            """)
    List<ChatAttachment> findByOwnerAndIdIn(@Param("owner") User owner, @Param("ids") Collection<String> ids);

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
              and a.session is not null and a.session.archivedAt is null and a.state in :states
            """)
    List<Long> findSessionIdsWithFiles(@Param("owner") User owner,
                                      @Param("chatBot") ChatBot chatBot,
                                      @Param("states") Collection<AttachmentState> states);

    @Query("""
            select coalesce(sum(a.sizeBytes), 0) from ChatAttachment a
            left join a.session s
            where a.owner = :owner and a.state in :states
              and (s is null or s.archivedAt is null)
            """)
    long sumBytes(@Param("owner") User owner, @Param("states") Collection<AttachmentState> states);

    /** Total physical bytes stored for {@code owner} across active AND archived sessions (prevents archive quota bypass, A20). */
    @Query("select coalesce(sum(a.sizeBytes), 0) from ChatAttachment a where a.owner = :owner and a.state in :states")
    long sumAllPhysicalBytesForOwner(@Param("owner") User owner, @Param("states") Collection<AttachmentState> states);

    /**
     * Private files of every user, newest first. The text is searched in the file name, owner, chatbot and
     * conversation title. A blank text matches all rows.
     */
    default Page<ChatAttachment> searchForAdmin(String q, Pageable pageable) {
        return searchForAdmin(q, true, pageable);
    }

    /** @param archived false leaves out files of conversations that their owner deleted */
    default Page<ChatAttachment> searchForAdmin(String q, boolean archived, Pageable pageable) {
        return findAll((file, query, cb) -> {
            if (query.getResultType() != Long.class) {
                query.orderBy(cb.desc(file.get("createdAt")), cb.desc(file.get("id")));
            }
            var owner = file.join("owner");
            // A draft has no conversation yet and must still be listed.
            var session = file.join("session", jakarta.persistence.criteria.JoinType.LEFT);
            var filter = TextSearch.matches(cb, q, List.of(file.get("displayName"), owner.get("username"),
                    owner.get("fullName"), file.join("chatBot").get("name"), session.get("title")));
            return archived ? filter : cb.and(filter, cb.isNull(session.get("archivedAt")));
        }, pageable);
    }

    /** Files of every user uploaded before the retention cutoff, oldest first. */
    @Query("select a.id from ChatAttachment a where a.createdAt < :cutoff order by a.createdAt asc")
    List<String> findIdsCreatedBefore(@Param("cutoff") java.time.LocalDateTime cutoff);

    /** Uploads that were never sent with a message, older than the lifetime of a draft. */
    @Query("select a.id from ChatAttachment a where a.session is null and a.createdAt < :cutoff order by a.createdAt asc")
    List<String> findAbandonedDrafts(@Param("cutoff") java.time.LocalDateTime cutoff);

    /** Bytes still stored for every user, including drafts that were never sent. */
    @Query("select coalesce(sum(a.sizeBytes), 0) from ChatAttachment a")
    long sumAllBytes();

    /** Count of non-archived private files (for delegated non-admin file managers, A05). */
    @Query("select count(a) from ChatAttachment a left join a.session s where s is null or s.archivedAt is null")
    long countNonArchived();

    /** Bytes of non-archived private files (for delegated non-admin file managers, A05). */
    @Query("select coalesce(sum(a.sizeBytes), 0) from ChatAttachment a left join a.session s where s is null or s.archivedAt is null")
    long sumNonArchivedBytes();

    /** Locks an attachment row before destructive admin/retention operations to prevent concurrent races (A05, A14). */
    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @Query("select a from ChatAttachment a left join fetch a.session where a.id = :id")
    Optional<ChatAttachment> findByIdForUpdate(@Param("id") String id);
}
