package com.hnp.privatechatbot.repository;

import com.hnp.privatechatbot.entity.PublicChatUsage;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDate;
import java.util.Optional;

/** Persistence operations for durable daily {@link PublicChatUsage} counters. */
public interface PublicChatUsageRepository extends JpaRepository<PublicChatUsage, PublicChatUsage.UsageId> {

    Optional<PublicChatUsage> findByUsageDateAndChatbotId(LocalDate usageDate, Long chatbotId);

    /** Returns combined tokens consumed across all public chatbots on {@code usageDate}. */
    @Query("SELECT COALESCE(SUM(u.totalTokens), 0) FROM PublicChatUsage u WHERE u.usageDate = :usageDate")
    long sumTotalTokensByDate(@Param("usageDate") LocalDate usageDate);

    /** Returns combined requests handled across all public chatbots on {@code usageDate}. */
    @Query("SELECT COALESCE(SUM(u.requestCount), 0) FROM PublicChatUsage u WHERE u.usageDate = :usageDate")
    long sumRequestsByDate(@Param("usageDate") LocalDate usageDate);
}
