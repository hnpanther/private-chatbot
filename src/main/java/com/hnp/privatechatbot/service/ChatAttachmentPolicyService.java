package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.entity.AttachmentFormat;
import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.entity.Permission;
import com.hnp.privatechatbot.entity.Role;
import com.hnp.privatechatbot.entity.User;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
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

    @Lazy
    @Autowired(required = false)
    private ChatbotAccessService chatbotAccessService;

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
        return resolveInternal(user, false);
    }

    /**
     * Resolves attachment/image permissions specifically for {@code bot}.
     * When a department manager uses another department's chatbot as a regular user (not managing it),
     * department-manager roles do not grant private file/image upload or download rights on that chatbot.
     */
    public Policy resolveForChatBot(User user, ChatBot bot) {
        if (user == null || bot == null || chatbotAccessService == null || chatbotAccessService.isManagerOf(user, bot)) {
            return resolveInternal(user, false);
        }
        return resolveInternal(user, true);
    }

    private Policy resolveInternal(User user, boolean excludeDeptManagerRoles) {
        if (user == null || user.getRoles() == null) {
            return new Policy(false, false, 0, EnumSet.noneOf(AttachmentFormat.class),
                    maxFilesPerMessage, maxFilesPerSession, maxStoragePerUser, draftTtlHours,
                    false, false, false, false, false, false);
        }
        Set<Permission> effectivePerms = EnumSet.noneOf(Permission.class);
        for (Role role : user.getRoles()) {
            if (role == null) continue;
            if (excludeDeptManagerRoles && ChatbotAccessService.isDepartmentManagerRole(role)) continue;
            effectivePerms.addAll(role.getEffectivePermissions());
        }
        boolean download = effectivePerms.contains(Permission.CHAT_DOWNLOAD_ATTACHMENT);
        boolean attachImage = effectivePerms.contains(Permission.CHAT_ATTACH_IMAGE);
        boolean downloadImage = effectivePerms.contains(Permission.CHAT_DOWNLOAD_IMAGE);
        boolean thumbnail = effectivePerms.contains(Permission.CHAT_VIEW_IMAGE_THUMBNAIL);
        boolean viewOcr = effectivePerms.contains(Permission.CHAT_VIEW_OCR_TEXT);
        boolean useOcr = effectivePerms.contains(Permission.CHAT_USE_IMAGE_OCR);
        boolean useVision = effectivePerms.contains(Permission.CHAT_USE_IMAGE_VISION);
        boolean attachFile = effectivePerms.contains(Permission.CHAT_ATTACH_FILE);
        if (!attachFile && !attachImage) {
            return new Policy(false, download, 0, EnumSet.noneOf(AttachmentFormat.class),
                    maxFilesPerMessage, maxFilesPerSession, maxStoragePerUser, draftTtlHours,
                    false, downloadImage, thumbnail, viewOcr, useOcr, useVision);
        }
        long chosen = 0;
        boolean ceiling = false;
        Set<AttachmentFormat> formats = EnumSet.noneOf(AttachmentFormat.class);
        boolean allDocuments = false;
        boolean allImages = false;
        for (Role role : user.getRoles()) {
            if (role == null) {
                continue;
            }
            if (excludeDeptManagerRoles && ChatbotAccessService.isDepartmentManagerRole(role)) {
                continue;
            }
            boolean files = role.getEffectivePermissions().contains(Permission.CHAT_ATTACH_FILE);
            boolean images = role.getEffectivePermissions().contains(Permission.CHAT_ATTACH_IMAGE);
            if (!files && !images) {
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
            Set<AttachmentFormat> stored = role.getAttachmentFormats();
            if (stored == null || stored.isEmpty()) {
                allDocuments |= files;
                allImages |= images;
            } else {
                for (AttachmentFormat format : stored) {
                    if (format == null) {
                        continue;
                    }
                    if (format.isImage() && images) {
                        formats.add(format);
                    } else if (!format.isImage() && files) {
                        formats.add(format);
                    }
                }
            }
        }
        if (allDocuments) {
            formats.addAll(AttachmentFormat.documents());
        }
        if (allImages) {
            formats.add(AttachmentFormat.PNG);
            formats.add(AttachmentFormat.JPEG);
        }
        long maxBytes = ceiling ? hardMaxBytes : Math.min(hardMaxBytes, chosen == 0 ? defaultMaxBytes : chosen);
        return new Policy(!formats.isEmpty(), download, maxBytes, formats,
                maxFilesPerMessage, maxFilesPerSession, maxStoragePerUser, draftTtlHours,
                attachImage && (formats.contains(AttachmentFormat.PNG) || formats.contains(AttachmentFormat.JPEG)),
                downloadImage, thumbnail, viewOcr, useOcr, useVision);
    }

    public long getHardMaxBytes() {
        return hardMaxBytes;
    }

    /**
     * Effective upload rules for the signed-in user.
     * Document download and image download stay separate, as do thumbnail, OCR and vision.
     */
    public record Policy(
            boolean canUpload,
            boolean canDownload,
            long maxBytes,
            Set<AttachmentFormat> formats,
            int maxFilesPerMessage,
            int maxFilesPerSession,
            long maxStoragePerUser,
            int draftTtlHours,
            boolean canAttachImage,
            boolean canDownloadImage,
            boolean canViewThumbnail,
            boolean canViewOcr,
            boolean canUseOcr,
            boolean canUseVision) {
    }
}
