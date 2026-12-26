package com.hnp.privatechatbot.repository;

import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.entity.Department;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

/** Data access for {@link ChatBot} entities. */
public interface ChatBotRepository extends JpaRepository<ChatBot, Long> {

    /** All active chatbots sorted by department name — used by the admin listing. */
    List<ChatBot> findByActiveTrueOrderByDepartmentNameAsc();

    List<ChatBot> findByDepartmentAndActiveTrue(Department department);

    /**
     * Active chatbots whose department is in the given set.
     * Used to restrict non-admin users to their own department's bots.
     */
    @Query("SELECT cb FROM ChatBot cb WHERE cb.active = true AND cb.department IN :departments ORDER BY cb.department.name ASC")
    List<ChatBot> findByDepartmentsAndActiveTrue(@Param("departments") java.util.Set<Department> departments);

    /** All chatbots (active and inactive) belonging to the given departments for ROLE_DEPT_ADMIN management. */
    @Query("SELECT cb FROM ChatBot cb WHERE cb.department IN :departments ORDER BY cb.department.name ASC, cb.name ASC")
    List<ChatBot> findByDepartmentIn(@Param("departments") java.util.Collection<Department> departments);

    /** Finds an active chatbot published under the given URL slug for unauthenticated public chat. */
    java.util.Optional<ChatBot> findByPublicSlugIgnoreCaseAndPublicAccessTrueAndActiveTrue(String publicSlug);

    /** Looks up any chatbot using the given public slug to enforce uniqueness on save. */
    java.util.Optional<ChatBot> findByPublicSlugIgnoreCase(String publicSlug);

    /** Replaces a stored model key only when it is still the expected one. */
    @org.springframework.transaction.annotation.Transactional
    @org.springframework.data.jpa.repository.Modifying
    @Query("UPDATE ChatBot b SET b.llmApiKey = :replacement WHERE b.id = :id AND b.llmApiKey = :expected")
    int replaceModelKey(@Param("id") Long id, @Param("expected") String expected, @Param("replacement") String replacement);
}
