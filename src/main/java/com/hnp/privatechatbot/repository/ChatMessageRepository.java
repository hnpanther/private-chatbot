package com.hnp.privatechatbot.repository;

import com.hnp.privatechatbot.entity.ChatMessage;
import com.hnp.privatechatbot.entity.ChatSession;
import com.hnp.privatechatbot.entity.User;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/** Data access for {@link ChatMessage} entities. */
public interface ChatMessageRepository extends JpaRepository<ChatMessage, Long> {

    /**
     * One message that belongs to the authenticated user.
     * Session, owner and chatbot are loaded here because the view session is closed after the transaction.
     */
    @Query("""
            SELECT m FROM ChatMessage m
            JOIN FETCH m.session s
            JOIN FETCH s.user
            JOIN FETCH s.chatBot
            WHERE m.id = :id AND s.user = :user AND s.archivedAt IS NULL
            """)
    Optional<ChatMessage> findOwnedByUser(@Param("id") Long id, @Param("user") User user);

    /** All messages in a session in chronological order — used when rendering the chat view. */
    List<ChatMessage> findBySessionOrderByCreatedAtAsc(ChatSession session);

    /** Removes all messages belonging to a session before permanently deleting the session row. */
    void deleteBySession(ChatSession session);

    /**
     * The N most-recent messages in a session (newest first).
     * After retrieval, callers reverse the list to get chronological order for the LLM prompt.
     */
    @Query("SELECT m FROM ChatMessage m WHERE m.session = :session ORDER BY m.createdAt DESC LIMIT :limit")
    List<ChatMessage> findLastNBySession(@Param("session") ChatSession session, @Param("limit") int limit);

    /**
     * Sums recorded prompt input tokens across assistant replies for admin analytics.
     * Excludes USER rows so prompt tokens are not double-counted (A17).
     */
    @Query("SELECT COALESCE(SUM(m.inputTokens), 0) FROM ChatMessage m WHERE m.role = com.hnp.privatechatbot.entity.ChatMessage.Role.ASSISTANT")
    long sumTotalInputTokens();

    /** Sums all recorded completion output tokens across conversations for admin analytics. */
    @Query("SELECT COALESCE(SUM(m.outputTokens), 0) FROM ChatMessage m WHERE m.role = com.hnp.privatechatbot.entity.ChatMessage.Role.ASSISTANT")
    long sumTotalOutputTokens();

    /**
     * Sums combined prompt + completion tokens consumed across a specific user's sessions since {@code since}.
     * Note: Assistant turns record both estimated prompt tokens and completion tokens; to avoid double-counting
     * user prompt tokens stored on USER turns, we sum outputTokens on ASSISTANT turns plus inputTokens on ASSISTANT turns
     * (falling back to USER inputTokens only when no assistant reply exists).
     */
    @Query("""
            SELECT COALESCE(SUM(
                CASE WHEN m.role = com.hnp.privatechatbot.entity.ChatMessage.Role.ASSISTANT
                     THEN COALESCE(m.inputTokens, 0) + COALESCE(m.outputTokens, 0)
                     ELSE 0 END
            ), 0)
            FROM ChatMessage m
            WHERE m.session.user = :user
              AND m.createdAt >= :since
            """)
    long sumUserConsumedTokensSince(@Param("user") User user, @Param("since") LocalDateTime since);
}
