package com.hnp.privatechatbot.repository;

import com.hnp.privatechatbot.entity.TestResult;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

/** Persistence access for {@link TestResult} rows. */
public interface TestResultRepository extends JpaRepository<TestResult, Long> {

    List<TestResult> findByRunIdOrderByIdAsc(Long runId);
}
