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

import java.util.List;
import java.util.Optional;

/** Data access for {@link ChatSession} entities. */
public interface ChatSessionRepository extends JpaRepository<ChatSession, Long>, JpaSpecificationExecutor<ChatSession> {

    /** Sessions for a user within a specific chatbot, newest first (legacy ordering). */
    List<ChatSession> findByUserAndChatBotOrderByUpdatedAtDesc(User user, ChatBot chatBot);

    /** Sessions for a user within a specific chatbot, pinned conversations first then newest activity. */
    List<ChatSession> findByUserAndChatBotOrderByPinnedDescUpdatedAtDesc(User user, ChatBot chatBot);

    /** All sessions for a user across all chatbots. */
    List<ChatSession> findByUserOrderByUpdatedAtDesc(User user);

    /** Ownership-checked lookup — prevents one user reading another's session. */
    Optional<ChatSession> findByIdAndUser(Long id, User user);

    List<ChatSession> findByChatBot(ChatBot chatBot);

    /**
     * User, chatbot and department are loaded here because the audit view renders after the transaction
     * closes ({@code open-in-view=false}). A load graph keeps eager defaults, such as the parent department.
     */
    @Override
    @EntityGraph(type = EntityGraph.EntityGraphType.LOAD, attributePaths = {"user", "chatBot", "chatBot.department"})
    Page<ChatSession> findAll(Specification<ChatSession> filter, Pageable pageable);

    /**
     * One page of the audit list, newest activity first. The text is searched in the title, user, chatbot
     * and department.
     *
     * @param chatbotIds chatbots the auditor may read, or null for a global auditor
     * @param botId      only this chatbot, or null for all permitted chatbots
     */
    default Page<ChatSession> searchForAudit(String q, java.util.Collection<Long> chatbotIds, Long botId,
                                             Pageable pageable) {
        return findAll((session, query, cb) -> {
            if (query.getResultType() != Long.class) {
                query.orderBy(cb.desc(session.get("updatedAt")), cb.desc(session.get("id")));
            }
            var user = session.join("user");
            var bot = session.join("chatBot");
            var filter = TextSearch.matches(cb, q, List.of(session.get("title"), user.get("username"),
                    user.get("fullName"), bot.get("name"), bot.join("department").get("name")));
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
              AND (:chatBot IS NULL OR s.chatBot = :chatBot)
              AND (LOWER(s.title) LIKE LOWER(CONCAT('%', :query, '%'))
                   OR LOWER(m.content) LIKE LOWER(CONCAT('%', :query, '%')))
            ORDER BY s.pinned DESC, s.updatedAt DESC
            """)
    List<ChatSession> searchUserSessions(@Param("user") User user,
                                         @Param("chatBot") ChatBot chatBot,
                                         @Param("query") String query);
}
