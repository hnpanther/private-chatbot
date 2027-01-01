package com.hnp.privatechatbot.repository;

import com.hnp.privatechatbot.entity.GuardrailRule;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

/** Persistence access for {@link GuardrailRule} policy definitions. */
public interface GuardrailRuleRepository extends JpaRepository<GuardrailRule, Long> {

    List<GuardrailRule> findAllByOrderByPriorityAscIdAsc();

    List<GuardrailRule> findByEnabledTrueOrderByPriorityAscIdAsc();
}
