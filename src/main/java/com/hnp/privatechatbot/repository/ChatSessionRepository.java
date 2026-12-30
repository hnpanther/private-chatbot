package com.hnp.privatechatbot.repository;

import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.entity.ChatSession;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.util.TextSearch;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/** Data access for {@link ChatSession} entities. */
public interface ChatSessionRepository extends JpaRepository<ChatSession, Long>, JpaSpecificationExecutor<ChatSession> {

    /** Active (non-archived) sessions for a user within a specific chatbot, newest first (legacy ordering). */
    @Query("SELECT s FROM ChatSession s WHERE s.user = :user AND s.chatBot = :chatBot AND s.archivedAt IS NULL ORDER BY s.updatedAt DESC")
    List<ChatSession> findByUserAndChatBotOrderByUpdatedAtDesc(@Param("user") User user, @Param("chatBot") ChatBot chatBot);

    /** Active (non-archived) sessions for a user within a specific chatbot, pinned first then newest activity. */
    @Query("SELECT s FROM ChatSession s WHERE s.user = :user AND s.chatBot = :chatBot AND s.archivedAt IS NULL ORDER BY s.pinned DESC, s.updatedAt DESC")
    List<ChatSession> findByUserAndChatBotOrderByPinnedDescUpdatedAtDesc(@Param("user") User user, @Param("chatBot") ChatBot chatBot);

    /** All active (non-archived) sessions for a user across all chatbots. */
    @Query("SELECT s FROM ChatSession s WHERE s.user = :user AND s.archivedAt IS NULL ORDER BY s.updatedAt DESC")
    List<ChatSession> findByUserOrderByUpdatedAtDesc(@Param("user") User user);

    /** Ownership-checked lookup of an active (non-archived) session — prevents reading archived or others' sessions. */
    @Query("SELECT s FROM ChatSession s WHERE s.id = :id AND s.user = :user AND s.archivedAt IS NULL")
    Optional<ChatSession> findByIdAndUser(@Param("id") Long id, @Param("user") User user);

    List<ChatSession> findByChatBot(ChatBot chatBot);

    /** Counts user-deleted sessions currently residing in the ROLE_ADMIN archive. */
    long countByArchivedAtIsNotNull();

    /** IDs of all archived sessions, oldest deleted first (used when retention is switched to 0). */
    @Query("SELECT s.id FROM ChatSession s WHERE s.archivedAt IS NOT NULL ORDER BY s.archivedAt ASC")
    List<Long> findAllArchivedIds();

    /** IDs of archived sessions deleted at or before {@code cutoff}, oldest deleted first. */
    @Query("SELECT s.id FROM ChatSession s WHERE s.archivedAt IS NOT NULL AND s.archivedAt <= :cutoff ORDER BY s.archivedAt ASC")
    List<Long> findArchivedIdsBefore(@Param("cutoff") LocalDateTime cutoff);

    /**
     * User, chatbot and department are loaded here because the audit view renders after the transaction
     * closes ({@code open-in-view=false}). A load graph keeps eager defaults, such as the parent department.
     */
    @Override
    @EntityGraph(type = EntityGraph.EntityGraphType.LOAD, attributePaths = {"user", "chatBot", "chatBot.department"})
    Page<ChatSession> findAll(Specification<ChatSession> filter, Pageable pageable);

    /**
     * One page of the active (non-archived) audit list, newest activity first. The text is searched
     * in the title, user, chatbot and department.
     *
     * @param chatbotIds chatbots the auditor may read, or null for a global auditor
     * @param botId      only this chatbot, or null for all permitted chatbots
     */
    default Page<ChatSession> searchForAudit(String q, java.util.Collection<Long> chatbotIds, Long botId,
                                             Pageable pageable) {
        return searchForAudit(q, chatbotIds, botId, false, pageable);
    }

    /**
     * One page of the audit list, filtered strictly to either active sessions ({@code archivedOnly=false})
     * or user-deleted archived sessions ({@code archivedOnly=true}, restricted to {@code ROLE_ADMIN} by callers).
     */
    default Page<ChatSession> searchForAudit(String q, java.util.Collection<Long> chatbotIds, Long botId,
                                             boolean archivedOnly, Pageable pageable) {
        return findAll((session, query, cb) -> {
            if (query.getResultType() != Long.class) {
                if (archivedOnly) {
                    query.orderBy(cb.desc(session.get("archivedAt")), cb.desc(session.get("id")));
                } else {
                    query.orderBy(cb.desc(session.get("updatedAt")), cb.desc(session.get("id")));
                }
            }
            var user = session.join("user");
            var bot = session.join("chatBot");
            var filter = TextSearch.matches(cb, q, List.of(session.get("title"), user.get("username"),
                    user.get("fullName"), bot.get("name"), bot.join("department").get("name")));
            var archivePredicate = archivedOnly
                    ? cb.isNotNull(session.get("archivedAt"))
                    : cb.isNull(session.get("archivedAt"));
            filter = cb.and(filter, archivePredicate);
            if (chatbotIds != null) {
                filter = cb.and(filter, bot.get("id").in(chatbotIds));
            }
            return botId == null ? filter : cb.and(filter, cb.equal(bot.get("id"), botId));
        }, pageable);
    }

    /** One conversation for the audit transcript, with the same associations loaded. */
    @Query("""
            select s from ChatSession s
            join fetch s.user
            join fetch s.chatBot b
            join fetch b.department
            where s.id = :id
            """)
    Optional<ChatSession> findForAuditById(@Param("id") Long id);

    /**
     * Searches a user's sessions within a chatbot (or across all chatbots when {@code chatBot} is null)
     * matching either the conversation title or any message body case-insensitively.
     */
    @Query("""
            SELECT DISTINCT s FROM ChatSession s
            LEFT JOIN s.messages m
            WHERE s.user = :user
              AND s.archivedAt IS NULL
              AND (:chatBot IS NULL OR s.chatBot = :chatBot)
              AND (LOWER(s.title) LIKE LOWER(CONCAT('%', :query, '%'))
                   OR LOWER(m.content) LIKE LOWER(CONCAT('%', :query, '%')))
            ORDER BY s.pinned DESC, s.updatedAt DESC
            LIMIT 30
            """)
    List<ChatSession> searchUserSessions(@Param("user") User user,
                                         @Param("chatBot") ChatBot chatBot,
                                         @Param("query") String query);
}
