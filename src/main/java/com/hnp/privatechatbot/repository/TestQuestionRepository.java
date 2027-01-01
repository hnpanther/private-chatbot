package com.hnp.privatechatbot.repository;

import com.hnp.privatechatbot.entity.TestQuestion;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

/** Persistence access for {@link TestQuestion} records. */
public interface TestQuestionRepository extends JpaRepository<TestQuestion, Long> {

    List<TestQuestion> findByChatbotIdOrderByIdDesc(Long chatbotId);

    List<TestQuestion> findByChatbotIdAndEnabledTrueOrderByIdAsc(Long chatbotId);

    boolean existsByChatbotIdAndNormalizedQuestion(Long chatbotId, String normalizedQuestion);

    long countByChatbotId(Long chatbotId);
}
