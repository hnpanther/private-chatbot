package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.util.AfterCommit;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import java.util.function.Consumer;

/**
 * Durable post-commit physical blob deletion outbox backed by {@code blob_delete_queue} (A16).
 *
 * <p>Rows are inserted inside the caller's database transaction so a rollback leaves the file untouched.
 * Once committed, an immediate deletion attempt runs; if the process crashes or the storage backend
 * is temporarily unreachable, the scheduled worker retries idempotently with exponential backoff.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class BlobDeleteQueueService {

    private static final int BATCH_SIZE = 50;
    private static final long MAX_BACKOFF_MINUTES = 60L;

    private final JdbcTemplate jdbc;

    private volatile Consumer<String> deleter;

    /** Registers the physical blob deletion callback (wired by {@link DocumentStorageService}). */
    void registerDeleter(Consumer<String> deleter) {
        this.deleter = deleter;
    }

    /**
     * Records a pending physical deletion in the current database transaction and schedules an
     * immediate post-commit sweep.
     */
    public void enqueueInCurrentTransaction(String storageKey, Consumer<String> physicalDelete) {
        if (storageKey == null || storageKey.isBlank()) {
            return;
        }
        this.deleter = physicalDelete;
        LocalDateTime now = LocalDateTime.now();
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO blob_delete_queue (storage_key, created_at, attempts, next_attempt_at) VALUES (?, ?, 0, ?)",
                    new String[]{"id"});
            ps.setString(1, storageKey);
            ps.setTimestamp(2, Timestamp.valueOf(now));
            ps.setTimestamp(3, Timestamp.valueOf(now));
            return ps;
        }, keyHolder);
        Long queueId = extractGeneratedId(keyHolder);
        AfterCommit.run(() -> attemptDelete(queueId, storageKey, physicalDelete));
    }

    private static Long extractGeneratedId(KeyHolder keyHolder) {
        var keys = keyHolder.getKeys();
        if (keys != null && !keys.isEmpty()) {
            for (var entry : keys.entrySet()) {
                if ("id".equalsIgnoreCase(entry.getKey()) && entry.getValue() instanceof Number n) {
                    return n.longValue();
                }
            }
        }
        Number single = keyHolder.getKey();
        return single != null ? single.longValue() : null;
    }

    /** Scheduled sweep retrying any blob deletions that failed or survived a crash after commit. */
    @Scheduled(initialDelay = 60_000, fixedDelay = 300_000)
    public void processPendingDeletions() {
        Consumer<String> callback = this.deleter;
        if (callback == null) {
            return;
        }
        drainDue(callback);
    }

    /** Processes due deletion rows immediately (also callable directly from tests). */
    public int drainDue(Consumer<String> physicalDelete) {
        List<QueueRow> due = jdbc.query(
                "SELECT id, storage_key, attempts FROM blob_delete_queue WHERE next_attempt_at <= ? ORDER BY id ASC LIMIT ?",
                (rs, i) -> new QueueRow(rs.getLong(1), rs.getString(2), rs.getInt(3)),
                Timestamp.valueOf(LocalDateTime.now()), BATCH_SIZE);
        int deleted = 0;
        for (QueueRow row : due) {
            if (attemptDelete(row.id(), row.storageKey(), physicalDelete)) {
                deleted++;
            }
        }
        return deleted;
    }

    /** Counts pending deletion entries waiting in the outbox (for monitoring and tests). */
    public long pendingCount() {
        Long count = jdbc.queryForObject("SELECT count(*) FROM blob_delete_queue", Long.class);
        return count != null ? count : 0L;
    }

    private boolean attemptDelete(Long queueId, String storageKey, Consumer<String> physicalDelete) {
        try {
            physicalDelete.accept(storageKey);
            if (queueId != null) {
                jdbc.update("DELETE FROM blob_delete_queue WHERE id = ?", queueId);
            }
            return true;
        } catch (RuntimeException ex) {
            String msg = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
            if (msg.length() > 480) {
                msg = msg.substring(0, 480);
            }
            if (queueId != null) {
                int attempts = currentAttempts(queueId) + 1;
                long delayMinutes = Math.min(MAX_BACKOFF_MINUTES, 1L << Math.min(6, attempts));
                jdbc.update("UPDATE blob_delete_queue SET attempts = ?, next_attempt_at = ?, last_error = ? WHERE id = ?",
                        attempts, Timestamp.valueOf(LocalDateTime.now().plusMinutes(delayMinutes)), msg, queueId);
            }
            log.warn("Deferred blob deletion failed (will retry): key={}, reason={}", storageKey, msg);
            return false;
        }
    }

    private int currentAttempts(Long queueId) {
        Integer count = jdbc.query("SELECT attempts FROM blob_delete_queue WHERE id = ?",
                rs -> rs.next() ? rs.getInt(1) : 0, queueId);
        return count != null ? count : 0;
    }

    private record QueueRow(Long id, String storageKey, int attempts) {}
}
