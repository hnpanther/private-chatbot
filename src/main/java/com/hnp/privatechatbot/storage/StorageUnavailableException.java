package com.hnp.privatechatbot.storage;

import java.io.IOException;
import java.util.Optional;

/**
 * The file store did not answer: an S3-compatible store that cannot be reached, timed out, or
 * answered with a server error. A missing object is {@link java.nio.file.NoSuchFileException},
 * and a refusal (HTTP 4xx) stays a plain {@link IOException}.
 *
 * <p>Callers that already handle a failed read keep working. The chat API answers this with
 * HTTP 503, including when a service wrapped it ({@link #findIn}).
 */
public class StorageUnavailableException extends IOException {

    public StorageUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }

    /** This exception anywhere in the cause chain, up to a small depth. */
    public static Optional<StorageUnavailableException> findIn(Throwable error) {
        Throwable current = error;
        for (int depth = 0; current != null && depth < 16; depth++) {
            if (current instanceof StorageUnavailableException unavailable) {
                return Optional.of(unavailable);
            }
            if (current.getCause() == current) {
                break;
            }
            current = current.getCause();
        }
        return Optional.empty();
    }
}
