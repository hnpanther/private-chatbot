package com.hnp.privatechatbot.repository;

import com.hnp.privatechatbot.entity.Department;
import com.hnp.privatechatbot.entity.DocumentListInfo;
import com.hnp.privatechatbot.entity.KnowledgeDocument;
import com.hnp.privatechatbot.util.TextSearch;
import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.CriteriaQuery;
import jakarta.persistence.criteria.Expression;
import jakarta.persistence.criteria.From;
import jakarta.persistence.criteria.Predicate;
import jakarta.persistence.criteria.Root;
import org.springframework.data.jpa.domain.Specification;

import java.util.Collection;
import java.util.List;
import java.util.function.Function;

/**
 * Conditions of the knowledge base list. Every one is a subquery instead of a join, so a document assigned
 * to several chatbots is counted and listed once.
 */
public final class DocumentFilters {

    /** State filter of the list. Each value counts the same documents as the tile with that name. */
    public enum State { ALL, INDEXED, ACTIVE, FAILED, DISABLED, SUPERSEDED, DRAFT }

    private DocumentFilters() {
    }

    /**
     * Access rule of a caller who is not a full administrator. It is the same rule as
     * {@link KnowledgeDocumentRepository#findVisibleForDepartments} joined with
     * {@link KnowledgeDocumentRepository#findVisibleForChatBotIds}.
     */
    public static Specification<KnowledgeDocument> visibleTo(Collection<Department> departments,
                                                              Collection<Long> delegatedBotIds) {
        return (doc, query, cb) -> {
            Predicate visible = cb.disjunction();
            if (!departments.isEmpty()) {
                visible = cb.or(visible, doc.get("department").in(departments),
                        hasBot(doc, query, cb, bot -> bot.get("department").in(departments)));
            }
            if (!delegatedBotIds.isEmpty()) {
                visible = cb.or(visible, cb.and(cb.isFalse(doc.get("globalScope")),
                        hasBot(doc, query, cb, bot -> bot.get("id").in(delegatedBotIds))));
            }
            return visible;
        };
    }

    /** Documents this chatbot can answer from: assigned to it, or shared with every chatbot. */
    public static Specification<KnowledgeDocument> usedBy(long botId) {
        return (doc, query, cb) -> cb.or(cb.isTrue(doc.get("globalScope")),
                hasBot(doc, query, cb, bot -> cb.equal(bot.get("id"), botId)));
    }

    /** Searches the file name, uploader, department, catalog title, number and types, and assigned chatbots. */
    public static Specification<KnowledgeDocument> text(String q) {
        return (doc, query, cb) -> {
            var bots = query.subquery(String.class);
            From<?, ?> bot = bots.correlate(doc).join("assignedChatBots");
            bots.select(cb.function("string_agg", String.class, bot.<String>get("name"), cb.literal(" ")));
            var department = query.subquery(String.class);
            Root<Department> owner = department.from(Department.class);
            department.select(owner.get("name")).where(cb.equal(owner, doc.get("department")));
            return TextSearch.matches(cb, q, List.of(doc.get("originalFilename"), doc.get("uploadedBy"),
                    department, info(doc, query, cb, "title"), info(doc, query, cb, "documentNumber"),
                    info(doc, query, cb, "typeNames"), bots));
        };
    }

    /** A job state takes precedence over the last published state, as it does in the table. */
    public static Specification<KnowledgeDocument> state(State state) {
        return (doc, query, cb) -> switch (state) {
            case ALL -> cb.conjunction();
            case INDEXED -> cb.equal(doc.get("status"), KnowledgeDocument.Status.INDEXED);
            case ACTIVE -> info(doc, query, cb, "jobState").in("RUNNING", "QUEUED");
            case FAILED -> cb.or(cb.equal(info(doc, query, cb, "jobState"), "FAILED"),
                    cb.and(cb.isNull(info(doc, query, cb, "jobState")),
                            cb.equal(doc.get("status"), KnowledgeDocument.Status.FAILED)));
            case DISABLED -> cb.isFalse(doc.get("enabled"));
            case SUPERSEDED -> cb.equal(doc.get("validity"), KnowledgeDocument.Validity.SUPERSEDED);
            case DRAFT -> cb.equal(doc.get("validity"), KnowledgeDocument.Validity.DRAFT);
        };
    }

    private static Predicate hasBot(Root<KnowledgeDocument> doc, CriteriaQuery<?> query, CriteriaBuilder cb,
                                    Function<From<?, ?>, Predicate> condition) {
        var bots = query.subquery(Long.class);
        From<?, ?> bot = bots.correlate(doc).join("assignedChatBots");
        bots.select(bot.get("id")).where(condition.apply(bot));
        return cb.exists(bots);
    }

    private static Expression<String> info(Root<KnowledgeDocument> doc, CriteriaQuery<?> query,
                                           CriteriaBuilder cb, String field) {
        var info = query.subquery(String.class);
        Root<DocumentListInfo> row = info.from(DocumentListInfo.class);
        return info.select(row.get(field)).where(cb.equal(row.get("documentId"), doc.get("id")));
    }
}
