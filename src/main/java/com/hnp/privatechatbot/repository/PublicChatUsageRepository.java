package com.hnp.privatechatbot.repository;

import com.hnp.privatechatbot.entity.PublicChatUsage;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.Optional;

/** Persistence operations for durable daily {@link PublicChatUsage} counters. */
public interface PublicChatUsageRepository extends JpaRepository<PublicChatUsage, PublicChatUsage.UsageId> {

    Optional<PublicChatUsage> findByUsageDateAndChatbotId(LocalDate usageDate, Long chatbotId);

    /** Adds one answer to an existing row. Returns 0 when the chatbot has no row for this day. */
    @Transactional
    @Modifying
    @Query("UPDATE PublicChatUsage u SET u.requestCount = u.requestCount + 1, u.totalTokens = u.totalTokens + :tokens "
            + "WHERE u.usageDate = :usageDate AND u.chatbotId = :chatbotId")
    int add(@Param("usageDate") LocalDate usageDate, @Param("chatbotId") Long chatbotId, @Param("tokens") long tokens);

    /** Creates the row of this day with one answer. Fails when it already exists. */
    @Transactional
    @Modifying
    @Query(value = "INSERT INTO public_chat_usage (usage_date, chatbot_id, request_count, total_tokens) "
            + "VALUES (:usageDate, :chatbotId, 1, :tokens)", nativeQuery = true)
    void insertFirst(@Param("usageDate") LocalDate usageDate, @Param("chatbotId") Long chatbotId, @Param("tokens") long tokens);

    /** Returns combined tokens consumed across all public chatbots on {@code usageDate}. */
    @Query("SELECT COALESCE(SUM(u.totalTokens), 0) FROM PublicChatUsage u WHERE u.usageDate = :usageDate")
    long sumTotalTokensByDate(@Param("usageDate") LocalDate usageDate);

    /** Returns combined requests handled across all public chatbots on {@code usageDate}. */
    @Query("SELECT COALESCE(SUM(u.requestCount), 0) FROM PublicChatUsage u WHERE u.usageDate = :usageDate")
    long sumRequestsByDate(@Param("usageDate") LocalDate usageDate);
}
