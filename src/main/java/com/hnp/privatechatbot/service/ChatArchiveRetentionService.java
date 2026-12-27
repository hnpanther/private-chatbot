package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.repository.ChatSessionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;

/**
 * Nightly retention job that permanently purges expired user-deleted (archived) chat sessions.
 *
 * <p>Policy values stored in {@link AppSettingService#KEY_CHAT_ARCHIVE_RETENTION_DAYS}:
 * <ul>
 *   <li>{@code -1}: keep archived conversations indefinitely (never purge automatically).</li>
 *   <li>{@code 0}: delete immediately on user delete; nightly run also clears any previously archived rows.</li>
 *   <li>{@code N >= 1}: keep archived conversations for at most {@code N} days after {@code archivedAt},
 *       then permanently delete expired sessions, their messages, and their private attachments.</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ChatArchiveRetentionService {

    private final ChatSessionRepository sessionRepository;
    private final ChatService chatService;
    private final AppSettingService appSettingService;

    /** Runs nightly (default 03:00 in the configured application timezone) to purge expired archived sessions. */
    @Scheduled(cron = "${app.chat.archive.purge-cron:0 0 3 * * *}")
    public void runNightlyPurge() {
        try {
            purgeExpiredArchivedSessions();
        } catch (RuntimeException ex) {
            log.warn("Nightly chat archive purge failed and will retry on the next scheduled run", ex);
        }
    }

    /**
     * Permanently deletes every archived conversation that exceeds the configured retention period.
     * Each session is purged inside its own transaction so a single failure never blocks the remaining sessions.
     *
     * @return number of archived conversations permanently deleted
     */
    public int purgeExpiredArchivedSessions() {
        int retentionDays = appSettingService.getChatArchiveRetentionDays();
        if (retentionDays < 0) {
            log.debug("Chat archive retention is unlimited (-1); skipping purge");
            return 0;
        }
        List<Long> expiredIds = retentionDays == 0
                ? sessionRepository.findAllArchivedIds()
                : sessionRepository.findArchivedIdsBefore(LocalDateTime.now().minusDays(retentionDays));
        if (expiredIds.isEmpty()) {
            return 0;
        }
        int purged = 0;
        for (Long id : expiredIds) {
            try {
                if (chatService.permanentlyDeleteArchivedSession(id, "archive-retention-job")) {
                    purged++;
                }
            } catch (RuntimeException ex) {
                log.warn("Expired archived session could not be purged: id={}, reason={}", id, ex.getMessage());
            }
        }
        log.info("Chat archive retention purge finished: retentionDays={}, expired={}, purged={}",
                retentionDays, expiredIds.size(), purged);
        return purged;
    }
}
