package com.hnp.privatechatbot.entity;

/**
 * Lifecycle of a private chat file. The bytes are never a knowledge-base document.
 * Extraction waits on the shared Tika worker and, when that service is down, stays {@link #QUEUED}.
 */
public enum AttachmentState {
    /** Accepted by the type check. Older rows used this before extraction was queued. */
    QUARANTINED,
    /** Waiting for the single Tika worker, or for Tika to come back. */
    QUEUED,
    /** The worker is reading this file now. A restart puts it back to {@link #QUEUED}. */
    EXTRACTING,
    /** Extracted text is stored on the row. It is not yet sent to the model. */
    READY,
    /** The file itself is kept, but its text could not be read. */
    FAILED,
    EXPIRED,
    DELETING
}
