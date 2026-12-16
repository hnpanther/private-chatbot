package com.hnp.privatechatbot.repository;

import com.hnp.privatechatbot.entity.AnalysisSnapshot;
import com.hnp.privatechatbot.entity.User;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

/** Owner-scoped verified spreadsheet results. */
public interface AnalysisSnapshotRepository extends JpaRepository<AnalysisSnapshot, String> {

    Optional<AnalysisSnapshot> findByIdAndOwner(String id, User owner);

    Optional<AnalysisSnapshot> findFirstByOwnerAndSession_IdOrderByCreatedAtDesc(User owner, Long sessionId);
}
