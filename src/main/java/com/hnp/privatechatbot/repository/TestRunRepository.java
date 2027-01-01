package com.hnp.privatechatbot.repository;

import com.hnp.privatechatbot.entity.TestRun;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

/** Persistence access for {@link TestRun} execution headers. */
public interface TestRunRepository extends JpaRepository<TestRun, Long> {

    List<TestRun> findTop20ByChatbotIdOrderByStartedAtDescIdDesc(Long chatbotId);

    List<TestRun> findTop20ByOrderByStartedAtDescIdDesc();

    long countByChatbotId(Long chatbotId);
}
