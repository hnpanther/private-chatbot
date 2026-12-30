package com.hnp.privatechatbot.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.LocalDateTime;

/**
 * Append-only, content-free token usage ledger backed by {@code token_usage_ledger} (A17).
 *
 * <p>Records every model call (answers, regenerations, failed/cancelled attempts, report planning,
 * and private section summaries) independently of {@code chat_messages} so hard deletion, archive
 * purging, or regeneration can never erase historical quota consumption.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class TokenUsageLedgerService {

    public static final String CALL_CHAT = "CHAT";
    public static final String CALL_FAILED_STREAM = "FAILED_STREAM";
    public static final String CALL_UNANSWERED_READING = "UNANSWERED_READING";
    public static final String CALL_SECTION_SUMMARY = "SECTION_SUMMARY";
    public static final String CALL_REPORT_PLANNER = "REPORT_PLANNER";

    private final JdbcTemplate jdbc;

    /** Appends an immutable, content-free token usage record. */
    public void record(Long userId,
                       Long chatbotId,
                       Long sessionId,
                       String callType,
                       long inputTokens,
                       long outputTokens,
                       boolean estimated) {
        long safeIn = Math.max(0L, inputTokens);
        long safeOut = Math.max(0L, outputTokens);
        if (safeIn == 0L && safeOut == 0L) {
            return;
        }
        try {
            jdbc.update("""
                    INSERT INTO token_usage_ledger
                        (user_id, chatbot_id, session_id, call_type, input_tokens, output_tokens, estimated, created_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    userId, chatbotId, sessionId,
                    callType != null ? callType : CALL_CHAT,
                    safeIn, safeOut, estimated,
                    Timestamp.valueOf(LocalDateTime.now()));
        } catch (RuntimeException ex) {
            log.warn("Could not append token usage ledger entry: userId={}, callType={}, reason={}",
                    userId, callType, ex.getMessage());
        }
    }

    /** Total input + output tokens recorded in the ledger for {@code userId} since {@code since}. */
    public long sumUserTokensSince(Long userId, LocalDateTime since) {
        if (userId == null || since == null) {
            return 0L;
        }
        Long sum = jdbc.queryForObject(
                "SELECT COALESCE(SUM(input_tokens + output_tokens), 0) FROM token_usage_ledger WHERE user_id = ? AND created_at >= ?",
                Long.class, userId, Timestamp.valueOf(since));
        return sum != null ? sum : 0L;
    }

    public long sumAllInputTokens() {
        Long sum = jdbc.queryForObject("SELECT COALESCE(SUM(input_tokens), 0) FROM token_usage_ledger", Long.class);
        return sum != null ? sum : 0L;
    }

    public long sumAllOutputTokens() {
        Long sum = jdbc.queryForObject("SELECT COALESCE(SUM(output_tokens), 0) FROM token_usage_ledger", Long.class);
        return sum != null ? sum : 0L;
    }
}
