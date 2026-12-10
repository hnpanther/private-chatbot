package com.hnp.privatechatbot.service.tika;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.util.function.Supplier;

/**
 * Contract for communicating with the two-lane Apache Tika 4.1 extraction servers
 * ({@code deploy/docker/tools/tika}) over HTTP.
 *
 * <ul>
 *   <li>{@link Lane#TEXT} ({@code tika-text:9998}) — Fast text &amp; metadata extraction for Office
 *       documents and digital-text PDFs (no OCR overhead).</li>
 *   <li>{@link Lane#OCR} ({@code tika-ocr:9999}) — Persian + English Tesseract OCR extraction for
 *       images and scanned or broken-encoding PDFs.</li>
 * </ul>
 */
public interface TikaClient {

    /** Extraction lane targeting either the fast text container or the OCR container. */
    enum Lane { TEXT, OCR }

    /**
     * Streams a document's bytes to the selected Tika container and parses the returned XHTML.
     *
     * @param lane          target Tika container ({@link Lane#TEXT} or {@link Lane#OCR})
     * @param preset        optional Tika 4.1 server preset (e.g. {@code "every-page"}, {@code "ocr-only"}), or null
     * @param body          stream supplier opening the stored file bytes on disk
     * @param size          exact byte length of the file
     * @param contentType   optional MIME type hint
     * @param extension     optional lowercase file extension hint (without leading dot)
     * @param maxCharacters maximum extracted character budget
     */
    TikaReading read(Lane lane,
                     String preset,
                     Supplier<InputStream> body,
                     long size,
                     String contentType,
                     String extension,
                     long maxCharacters) throws IOException, InterruptedException;

    /** Thrown when the Tika container is unreachable or temporarily saturated (HTTP 429). */
    final class Unavailable extends IOException {
        public Unavailable(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** Thrown when Tika permanently rejects or cannot parse the document format (HTTP 415 / 422). */
    final class Refused extends IOException {
        public Refused(String message) {
            super(message);
        }
    }

    /** Resolves {@code {base}/tika/xml} or {@code {base}/tika/preset/{preset}/xml}. */
    static URI endpoint(URI base, String preset) {
        String root = base.toString().replaceAll("/+$", "");
        return URI.create(root + (preset == null || preset.isBlank()
                ? "/tika/xml"
                : "/tika/preset/" + preset + "/xml"));
    }
}
