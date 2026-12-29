package com.hnp.privatechatbot.repository;

import com.hnp.privatechatbot.entity.MessageFeedback;
import com.hnp.privatechatbot.util.TextSearch;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;

import java.util.List;
import java.util.Optional;

/** Data access for {@link MessageFeedback}. */
public interface MessageFeedbackRepository extends JpaRepository<MessageFeedback, Long>,
        JpaSpecificationExecutor<MessageFeedback> {

    Optional<MessageFeedback> findByMessageId(Long messageId);

    List<MessageFeedback> findBySessionIdAndMessageIdIsNotNull(Long sessionId);

    long countByHelpfulAndSessionArchivedAtIsNull(boolean helpful);

    long countByHelpfulAndReviewedAndSessionArchivedAtIsNull(boolean helpful, boolean reviewed);

    /** The review view runs without a database session, so its associations are loaded here. */
    @Override
    @EntityGraph(type = EntityGraph.EntityGraphType.LOAD, attributePaths = {"session", "session.user", "session.chatBot"})
    Page<MessageFeedback> findAll(Specification<MessageFeedback> filter, Pageable pageable);

    /**
     * Review queue, newest first. Null filters match everything. The text is searched in the question,
     * answer, comment, review note and user. A conversation that its owner deleted is visible only in the archive of
     * the full administrator, so its copies are left out here.
     */
    default Page<MessageFeedback> searchQueue(String q, Boolean helpful, Boolean reviewed, Long botId,
                                              Pageable pageable) {
        return findAll((row, query, cb) -> {
            if (query.getResultType() != Long.class) {
                query.orderBy(cb.desc(row.get("updatedAt")), cb.desc(row.get("id")));
            }
            var session = row.join("session");
            var user = session.join("user");
            var filter = TextSearch.matches(cb, q, List.of(row.get("question"), row.get("answer"),
                    row.get("comment"), row.get("reviewNote"), user.get("username"), user.get("fullName")));
            filter = cb.and(filter, cb.isNull(session.get("archivedAt")));
            if (helpful != null) {
                filter = cb.and(filter, cb.equal(row.get("helpful"), helpful));
            }
            if (reviewed != null) {
                filter = cb.and(filter, cb.equal(row.get("reviewed"), reviewed));
            }
            return botId == null ? filter : cb.and(filter, cb.equal(session.get("chatBot").get("id"), botId));
        }, pageable);
    }
}
