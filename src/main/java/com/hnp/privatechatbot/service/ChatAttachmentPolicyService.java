package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.entity.AttachmentFormat;
import com.hnp.privatechatbot.entity.Permission;
import com.hnp.privatechatbot.entity.Role;
import com.hnp.privatechatbot.entity.User;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.EnumSet;
import java.util.Set;

/**
 * Resolves what one user may attach and download. Several groups combine by union:
 * the largest byte cap and the combined format list win.
 */
@Service
public class ChatAttachmentPolicyService {

    private final long defaultMaxBytes;
    private final long hardMaxBytes;
    private final int maxFilesPerMessage;
    private final int maxFilesPerSession;
    private final long maxStoragePerUser;
    private final int draftTtlHours;

    public ChatAttachmentPolicyService(
            @Value("${app.chat.attachment.max-file-bytes:20971520}") long defaultMaxBytes,
            @Value("${app.chat.attachment.hard-max-bytes:52428800}") long hardMaxBytes,
            @Value("${app.chat.attachment.max-files-per-message:5}") int maxFilesPerMessage,
            @Value("${app.chat.attachment.max-files-per-session:20}") int maxFilesPerSession,
            @Value("${app.chat.attachment.max-storage-per-user:524288000}") long maxStoragePerUser,
            @Value("${app.chat.attachment.draft-ttl-hours:24}") int draftTtlHours) {
        this.defaultMaxBytes = defaultMaxBytes;
        this.hardMaxBytes = Math.max(defaultMaxBytes, hardMaxBytes);
        this.maxFilesPerMessage = maxFilesPerMessage;
        this.maxFilesPerSession = maxFilesPerSession;
        this.maxStoragePerUser = maxStoragePerUser;
        this.draftTtlHours = draftTtlHours;
    }

    public Policy resolve(User user) {
        boolean download = user != null && user.hasPermission(Permission.CHAT_DOWNLOAD_ATTACHMENT);
        if (user == null || user.getRoles() == null || !user.hasPermission(Permission.CHAT_ATTACH_FILE)) {
            return new Policy(false, download, 0, EnumSet.noneOf(AttachmentFormat.class),
                    maxFilesPerMessage, maxFilesPerSession, maxStoragePerUser, draftTtlHours);
        }
        long chosen = 0;
        boolean ceiling = false;
        Set<AttachmentFormat> formats = EnumSet.noneOf(AttachmentFormat.class);
        boolean unrestrictedFormats = false;
        for (Role role : user.getRoles()) {
            if (role == null || !role.getEffectivePermissions().contains(Permission.CHAT_ATTACH_FILE)) {
                continue;
            }
            Long cap = role.getAttachmentMaxBytes();
            if (cap != null && cap < 0) {
                ceiling = true;
            } else if (cap != null && cap > 0) {
                chosen = Math.max(chosen, cap);
            } else {
                chosen = Math.max(chosen, defaultMaxBytes);
            }
            if (role.getAttachmentFormats() == null || role.getAttachmentFormats().isEmpty()) {
                unrestrictedFormats = true;
            } else {
                formats.addAll(role.getAttachmentFormats());
            }
        }
        if (unrestrictedFormats) {
            formats = EnumSet.allOf(AttachmentFormat.class);
        }
        long maxBytes = ceiling ? hardMaxBytes : Math.min(hardMaxBytes, chosen == 0 ? defaultMaxBytes : chosen);
        return new Policy(true, download, maxBytes, formats,
                maxFilesPerMessage, maxFilesPerSession, maxStoragePerUser, draftTtlHours);
    }

    public long getHardMaxBytes() {
        return hardMaxBytes;
    }

    /** Effective upload rules for the signed-in user. */
    public record Policy(
            boolean canUpload,
            boolean canDownload,
            long maxBytes,
            Set<AttachmentFormat> formats,
            int maxFilesPerMessage,
            int maxFilesPerSession,
            long maxStoragePerUser,
            int draftTtlHours) {
    }
}
