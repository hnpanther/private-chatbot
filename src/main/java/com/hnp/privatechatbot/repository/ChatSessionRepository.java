package com.hnp.privatechatbot.repository;

import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.entity.ChatSession;
import com.hnp.privatechatbot.entity.User;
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
