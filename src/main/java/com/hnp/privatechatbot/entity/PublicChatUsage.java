package com.hnp.privatechatbot.entity;

import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.Serializable;
import java.time.LocalDate;

/**
 * Durable daily aggregate metering of requests and estimated tokens consumed by anonymous visitors
 * on a public chatbot. Stores counters only — never visitor prompts or personal data.
 */
@Entity
@Table(name = "public_chat_usage")
@IdClass(PublicChatUsage.UsageId.class)
@Data
@NoArgsConstructor
public class PublicChatUsage {

    @Id
    @Column(name = "usage_date", nullable = false)
    private LocalDate usageDate;

    @Id
    @Column(name = "chatbot_id", nullable = false)
    private Long chatbotId;

    @Column(name = "request_count", nullable = false)
    private long requestCount = 0L;

    @Column(name = "total_tokens", nullable = false)
    private long totalTokens = 0L;

    public PublicChatUsage(LocalDate usageDate, Long chatbotId) {
        this.usageDate = usageDate;
        this.chatbotId = chatbotId;
    }

    /** Composite primary key for {@link PublicChatUsage}. */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class UsageId implements Serializable {
        private LocalDate usageDate;
        private Long chatbotId;
    }
}
