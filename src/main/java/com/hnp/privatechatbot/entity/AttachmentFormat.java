package com.hnp.privatechatbot.entity;

/**
 * File kinds a group may allow on a private chat attachment.
 * The stored extension and the sniffed content must both match one of these.
 */
public enum AttachmentFormat {
    TXT("txt", "text/plain", "متن ساده"),
    MARKDOWN("md", "text/markdown", "مارک‌داون"),
    CSV("csv", "text/csv", "CSV"),
    PDF("pdf", "application/pdf", "PDF"),
    DOCX("docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document", "Word"),
    PPTX("pptx", "application/vnd.openxmlformats-officedocument.presentationml.presentation", "PowerPoint"),
    XLSX("xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "Excel");

    private final String extension;
    private final String mediaType;
    private final String titleFa;

    AttachmentFormat(String extension, String mediaType, String titleFa) {
        this.extension = extension;
        this.mediaType = mediaType;
        this.titleFa = titleFa;
    }

    public String getExtension() {
        return extension;
    }

    public String getMediaType() {
        return mediaType;
    }

    public String getTitleFa() {
        return titleFa;
    }

    /** Maps a filename extension, including the {@code markdown} alias, to a supported kind. */
    public static AttachmentFormat fromExtension(String extension) {
        if (extension == null || extension.isBlank()) {
            return null;
        }
        String normalized = extension.trim().toLowerCase(java.util.Locale.ROOT);
        if ("markdown".equals(normalized)) {
            return MARKDOWN;
        }
        for (AttachmentFormat format : values()) {
            if (format.extension.equals(normalized)) {
                return format;
            }
        }
        return null;
    }
}
