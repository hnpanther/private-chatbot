package com.hnp.privatechatbot.repository;

import com.hnp.privatechatbot.entity.AnalysisReport;
import com.hnp.privatechatbot.entity.User;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

/** Owner-scoped report versions, excluding reports linked to archived conversations (A05). */
public interface AnalysisReportRepository extends JpaRepository<AnalysisReport, String> {

    @Query("""
            select r from AnalysisReport r
            left join r.session sess
            left join r.snapshot snap
            left join snap.session snapSess
            left join snap.attachment a
            left join a.session attSess
            where r.id = :id and r.owner = :owner
              and (sess is null or sess.archivedAt is null)
              and (snapSess is null or snapSess.archivedAt is null)
              and (attSess is null or attSess.archivedAt is null)
            """)
    Optional<AnalysisReport> findByIdAndOwner(@Param("id") String id, @Param("owner") User owner);

    @Query("""
            select r from AnalysisReport r
            left join r.session sess
            where r.owner = :owner and r.session.id = :sessionId
              and (sess is null or sess.archivedAt is null)
            order by r.createdAt desc
            limit 1
            """)
    Optional<AnalysisReport> findFirstByOwnerAndSession_IdOrderByCreatedAtDesc(@Param("owner") User owner,
                                                                               @Param("sessionId") Long sessionId);

    @Query("""
            select r from AnalysisReport r
            left join r.session sess
            left join r.snapshot snap
            left join snap.session snapSess
            where r.owner = :owner and r.snapshot.id = :snapshotId
              and (sess is null or sess.archivedAt is null)
              and (snapSess is null or snapSess.archivedAt is null)
            order by r.version desc
            limit 1
            """)
    Optional<AnalysisReport> findFirstByOwnerAndSnapshot_IdOrderByVersionDesc(@Param("owner") User owner,
                                                                              @Param("snapshotId") String snapshotId);
}
