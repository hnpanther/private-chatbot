package com.hnp.privatechatbot.repository;

import com.hnp.privatechatbot.entity.MessageFeedback;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

/** Data access for {@link MessageFeedback}. */
public interface MessageFeedbackRepository extends JpaRepository<MessageFeedback, Long> {

    Optional<MessageFeedback> findByMessageId(Long messageId);

    List<MessageFeedback> findBySessionIdAndMessageIdIsNotNull(Long sessionId);

    long countByHelpful(boolean helpful);

    long countByHelpfulAndReviewed(boolean helpful, boolean reviewed);

    /**
     * Review queue, newest first. Filters are collections and a zero id instead of null binds,
     * because PostgreSQL cannot infer the type of a null parameter.
     */
    @Query(value = """
            SELECT f FROM MessageFeedback f
            JOIN FETCH f.session s JOIN FETCH s.user JOIN FETCH s.chatBot b
            WHERE f.helpful IN :ratings AND f.reviewed IN :states AND (:botId = 0L OR b.id = :botId)
            ORDER BY f.updatedAt DESC, f.id DESC
            """,
            countQuery = """
            SELECT COUNT(f) FROM MessageFeedback f
            WHERE f.helpful IN :ratings AND f.reviewed IN :states
              AND (:botId = 0L OR f.session.chatBot.id = :botId)
            """)
    Page<MessageFeedback> findQueue(@Param("ratings") Collection<Boolean> ratings,
                                    @Param("states") Collection<Boolean> states,
                                    @Param("botId") long botId, Pageable pageable);
}
