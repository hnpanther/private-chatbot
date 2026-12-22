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

    /** The first run waits two minutes, so a restart never competes with application startup. */
    @Scheduled(initialDelay = 120_000,
            fixedDelayString = "${app.chat.attachment.retention-check-ms:3600000}")
    public void runScheduled() {
        try {
            purgeExpired();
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
        int deleted = 0;
        for (String id : expired) {
            try {
                attachments.deleteByAdmin(id, "retention-policy");
                deleted++;
            } catch (RuntimeException ex) {
                // The owner, an administrator or another application instance may have removed it already.
                log.warn("Expired attachment could not be deleted: id={}, reason={}", id, ex.getMessage());
            }
        }
        if (!expired.isEmpty()) {
            log.info("Attachment retention finished: days={}, expired={}, deleted={}", days, expired.size(), deleted);
        }
        return deleted;
    }
}
