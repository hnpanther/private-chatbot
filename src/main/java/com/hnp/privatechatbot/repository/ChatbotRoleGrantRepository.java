package com.hnp.privatechatbot.repository;

import com.hnp.privatechatbot.entity.ChatbotRoleGrant;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;

/**
 * Spring Data repository for per-chatbot delegated group permissions ({@link ChatbotRoleGrant}).
 */
public interface ChatbotRoleGrantRepository extends JpaRepository<ChatbotRoleGrant, Long> {

    @Query("""
            SELECT g FROM ChatbotRoleGrant g
            JOIN FETCH g.role r
            JOIN FETCH g.chatBot cb
            JOIN FETCH cb.department
            WHERE r.id = :roleId
            """)
    List<ChatbotRoleGrant> findByRoleId(@Param("roleId") Long roleId);

    @Query("""
            SELECT g FROM ChatbotRoleGrant g
            JOIN FETCH g.role r
            JOIN FETCH g.chatBot cb
            JOIN FETCH cb.department
            WHERE r.id IN :roleIds
            """)
    List<ChatbotRoleGrant> findByRoleIds(@Param("roleIds") Collection<Long> roleIds);

    @Query("""
            SELECT g FROM ChatbotRoleGrant g
            JOIN FETCH g.role r
            JOIN FETCH g.chatBot cb
            JOIN FETCH cb.department
            """)
    List<ChatbotRoleGrant> findAllWithRoleAndChatBot();

    @Modifying
    @Query("DELETE FROM ChatbotRoleGrant g WHERE g.role.id = :roleId")
    void deleteByRoleId(@Param("roleId") Long roleId);

    @Modifying
    @Query("DELETE FROM ChatbotRoleGrant g WHERE g.chatBot.id = :chatbotId")
    void deleteByChatBotId(@Param("chatbotId") Long chatbotId);
}
