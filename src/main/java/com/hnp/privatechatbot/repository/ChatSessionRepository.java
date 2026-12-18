package com.hnp.privatechatbot.repository;

import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.entity.ChatSession;
import com.hnp.privatechatbot.entity.User;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

/** Data access for {@link ChatSession} entities. */
public interface ChatSessionRepository extends JpaRepository<ChatSession, Long> {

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
     * Recent conversations for the audit page. User, chatbot and department are loaded here
     * because the view renders after the transaction closes ({@code open-in-view=false}).
     */
    @Query("""
            select s from ChatSession s
            join fetch s.user
            join fetch s.chatBot b
            join fetch b.department
            order by s.updatedAt desc
            """)
    List<ChatSession> findRecentForAudit(Pageable pageable);

    /** Recent conversations scoped strictly to a set of delegated chatbots for per-chatbot auditors. */
    @Query("""
            select s from ChatSession s
            join fetch s.user
            join fetch s.chatBot b
            join fetch b.department
            where b.id in :chatbotIds
            order by s.updatedAt desc
            """)
    List<ChatSession> findRecentForAuditByChatBotIds(@Param("chatbotIds") java.util.Collection<Long> chatbotIds,
                                                     Pageable pageable);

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
