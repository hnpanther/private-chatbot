package com.hnp.privatechatbot.repository;

import com.hnp.privatechatbot.entity.PromptTemplate;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

/** Persistence access for {@link PromptTemplate} slash-command templates. */
public interface PromptTemplateRepository extends JpaRepository<PromptTemplate, Long> {

    List<PromptTemplate> findAllByOrderBySlashKeyAsc();

    List<PromptTemplate> findByEnabledTrueOrderBySlashKeyAsc();

    Optional<PromptTemplate> findBySlashKeyIgnoreCase(String slashKey);
}
