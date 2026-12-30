package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.repository.ChatAttachmentRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;

/**
 * Deletes private chat files once they are older than the retention period set on {@code /admin/attachments}.
 *
 * <p>The age counts from the upload time. A period of zero keeps files until somebody deletes them.
 * Conversation text and organizational knowledge documents are never touched.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class AttachmentRetentionService {

    private final ChatAttachmentRepository attachmentRepository;
    private final ChatAttachmentService attachments;
    private final AppSettingService settings;

    @org.springframework.beans.factory.annotation.Value("${app.chat.attachment.draft-ttl-hours:24}")
    private int draftTtlHours = 24;

    /** The first run waits two minutes, so a restart never competes with application startup. */
    @Scheduled(initialDelay = 120_000,
            fixedDelayString = "${app.chat.attachment.retention-check-ms:3600000}")
    public void runScheduled() {
        try {
            purgeExpired();
            purgeAbandonedDrafts();
        } catch (RuntimeException ex) {
            log.warn("Attachment retention run failed and will be repeated on the next schedule", ex);
        }
    }

    /**
     * Removes every expired file. Each file uses its own transaction, so one failure keeps the others deleted.
     *
     * @return the number of deleted files
     */
    public int purgeExpired() {
        int days = settings.getAttachmentRetentionDays();
        if (days <= 0) {
            return 0;
        }
        List<String> expired = attachmentRepository.findIdsCreatedBefore(LocalDateTime.now().minusDays(days));
        int deleted = delete(expired, "retention-policy");
        if (!expired.isEmpty()) {
            log.info("Attachment retention finished: days={}, expired={}, deleted={}", days, expired.size(), deleted);
        }
        return deleted;
    }

    /** Removes files that a user attached but never sent, rechecking under lock so live binds never race (A14). */
    public int purgeAbandonedDrafts() {
        LocalDateTime cutoff = LocalDateTime.now().minusHours(Math.max(1, draftTtlHours));
        List<String> drafts = attachmentRepository.findAbandonedDrafts(cutoff);
        int deleted = 0;
        for (String id : drafts) {
            try {
                if (attachments.deleteAbandonedDraftIfStillEligible(id, cutoff)) {
                    deleted++;
                }
            } catch (RuntimeException ex) {
                log.warn("Abandoned draft could not be deleted: id={}, reason={}", id, ex.getMessage());
            }
        }
        if (!drafts.isEmpty()) {
            log.info("Abandoned drafts removed: found={}, deleted={}", drafts.size(), deleted);
        }
        return deleted;
    }

    private int delete(List<String> expired, String reason) {
        int deleted = 0;
        for (String id : expired) {
            try {
                attachments.deleteByAdmin(id, reason);
                deleted++;
            } catch (RuntimeException ex) {
                // The owner, an administrator or another application instance may have removed it already.
                log.warn("Expired attachment could not be deleted: id={}, reason={}", id, ex.getMessage());
            }
        }
        return deleted;
    }
}
