package com.hnp.privatechatbot.repository;

import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.entity.Department;
import com.hnp.privatechatbot.entity.KnowledgeDocument;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;

/**
 * Data access interface for {@link KnowledgeDocument} entities managed in the RAG knowledge base.
 */
public interface KnowledgeDocumentRepository extends JpaRepository<KnowledgeDocument, Long>,
        JpaSpecificationExecutor<KnowledgeDocument> {

    /** Compare duplicates within the requested assignment set only. */
    List<KnowledgeDocument> findBySha256AndGlobalScope(String sha256, boolean globalScope);

    /** All uploaded documents ordered newest first for full administrators. */
    List<KnowledgeDocument> findAllByOrderByCreatedAtDesc();

    /**
     * Documents visible to a department administrator: owned by one of their departments
     * or assigned exclusively/partially to chatbots within their departments.
     */
    @Query("""
            SELECT DISTINCT kd FROM KnowledgeDocument kd
            LEFT JOIN kd.assignedChatBots cb
            WHERE kd.department IN :departments
               OR cb.department IN :departments
            ORDER BY kd.createdAt DESC
            """)
    List<KnowledgeDocument> findVisibleForDepartments(@Param("departments") Collection<Department> departments);

    /** Documents assigned to any of the specified chatbots (for delegated per-chatbot RAG managers). */
    @Query("""
            SELECT DISTINCT kd FROM KnowledgeDocument kd
            JOIN kd.assignedChatBots cb
            WHERE kd.globalScope = false
              AND cb.id IN :chatbotIds
            ORDER BY kd.createdAt DESC
            """)
    List<KnowledgeDocument> findVisibleForChatBotIds(@Param("chatbotIds") Collection<Long> chatbotIds);

    /** Documents awaiting background processing on application startup recovery. */
    List<KnowledgeDocument> findByStatusInOrderByCreatedAtAsc(Collection<KnowledgeDocument.Status> statuses);

    /** Documents currently referencing a specific chatbot so associations can be cleaned up before bot deletion. */
    @Query("SELECT kd FROM KnowledgeDocument kd JOIN kd.assignedChatBots cb WHERE cb = :chatBot")
    List<KnowledgeDocument> findByAssignedChatBot(@Param("chatBot") ChatBot chatBot);
}
