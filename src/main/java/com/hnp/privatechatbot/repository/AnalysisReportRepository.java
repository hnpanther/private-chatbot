package com.hnp.privatechatbot.repository;

import com.hnp.privatechatbot.entity.AnalysisReport;
import com.hnp.privatechatbot.entity.User;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

/** Owner-scoped report versions. Queries never cross users. */
public interface AnalysisReportRepository extends JpaRepository<AnalysisReport, String> {

    Optional<AnalysisReport> findByIdAndOwner(String id, User owner);

    Optional<AnalysisReport> findFirstByOwnerAndSession_IdOrderByCreatedAtDesc(User owner, Long sessionId);

    Optional<AnalysisReport> findFirstByOwnerAndSnapshot_IdOrderByVersionDesc(User owner, String snapshotId);
}
