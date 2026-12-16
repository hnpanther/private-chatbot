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
    XLSX("xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "Excel"),
    PNG("png", "image/png", "تصویر PNG"),
    JPEG("jpeg", "image/jpeg", "تصویر JPEG");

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

    /** PNG and JPEG are granted only by the image permission, never by a document-format list. */
    public boolean isImage() {
        return this == PNG || this == JPEG;
    }

    /** Every supported kind except PNG and JPEG. */
    public static java.util.Set<AttachmentFormat> documents() {
        java.util.EnumSet<AttachmentFormat> documents = java.util.EnumSet.allOf(AttachmentFormat.class);
        documents.removeIf(AttachmentFormat::isImage);
        return documents;
    }

    /** Maps a filename extension, including the {@code markdown} and {@code jpg} aliases, to a supported kind. */
    public static AttachmentFormat fromExtension(String extension) {
        if (extension == null || extension.isBlank()) {
            return null;
        }
        String normalized = extension.trim().toLowerCase(java.util.Locale.ROOT);
        if ("markdown".equals(normalized)) {
            return MARKDOWN;
        }
        if ("jpg".equals(normalized)) {
            return JPEG;
        }
        for (AttachmentFormat format : values()) {
            if (format.extension.equals(normalized)) {
                return format;
            }
        }
        return null;
    }
}
