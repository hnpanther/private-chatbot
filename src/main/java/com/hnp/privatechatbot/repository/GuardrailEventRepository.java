package com.hnp.privatechatbot.repository;

import com.hnp.privatechatbot.entity.GuardrailEvent;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

/** Persistence access for content-free {@link GuardrailEvent} audit entries. */
public interface GuardrailEventRepository extends JpaRepository<GuardrailEvent, Long> {

    List<GuardrailEvent> findTop100ByOrderByCreatedAtDescIdDesc();
}
