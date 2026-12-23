package com.hnp.privatechatbot.repository;

import com.hnp.privatechatbot.entity.DataReport;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

/** Data access for {@link DataReport} entities. */
public interface DataReportRepository extends JpaRepository<DataReport, Long> {

    /** Reports for the admin list. LOAD keeps the eager parents of departments, which the view prints. */
    @EntityGraph(attributePaths = {"chatBots", "departments"}, type = EntityGraph.EntityGraphType.LOAD)
    @Query("SELECT r FROM DataReport r ORDER BY r.title")
    List<DataReport> findAllForAdmin();

    @EntityGraph(attributePaths = {"chatBots", "departments"}, type = EntityGraph.EntityGraphType.LOAD)
    @Query("SELECT r FROM DataReport r WHERE r.id = :id")
    Optional<DataReport> findForAdmin(@Param("id") Long id);

    /** Enabled reports of one chatbot. The caller still has to check the departments. */
    @Query("SELECT DISTINCT r FROM DataReport r JOIN r.chatBots b LEFT JOIN FETCH r.departments "
            + "WHERE r.enabled = true AND b.id = :chatbotId ORDER BY r.title")
    List<DataReport> findEnabledForChatbot(@Param("chatbotId") Long chatbotId);

    Optional<DataReport> findByTitle(String title);
}
