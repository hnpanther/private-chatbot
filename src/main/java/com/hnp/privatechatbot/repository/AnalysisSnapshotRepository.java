package com.hnp.privatechatbot.repository;

import com.hnp.privatechatbot.entity.AnalysisSnapshot;
import com.hnp.privatechatbot.entity.User;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

/** Owner-scoped verified spreadsheet results, excluding snapshots belonging to archived sessions (A05). */
public interface AnalysisSnapshotRepository extends JpaRepository<AnalysisSnapshot, String> {

    @Query("""
            select s from AnalysisSnapshot s
            left join s.session sess
            left join s.attachment a
            left join a.session attSess
            where s.id = :id and s.owner = :owner
              and (sess is null or sess.archivedAt is null)
              and (attSess is null or attSess.archivedAt is null)
            """)
    Optional<AnalysisSnapshot> findByIdAndOwner(@Param("id") String id, @Param("owner") User owner);

    @Query("""
            select s from AnalysisSnapshot s
            left join s.session sess
            left join s.attachment a
            left join a.session attSess
            where s.owner = :owner and s.session.id = :sessionId
              and (sess is null or sess.archivedAt is null)
              and (attSess is null or attSess.archivedAt is null)
            order by s.createdAt desc
            limit 1
            """)
    Optional<AnalysisSnapshot> findFirstByOwnerAndSession_IdOrderByCreatedAtDesc(@Param("owner") User owner,
                                                                                 @Param("sessionId") Long sessionId);
}
