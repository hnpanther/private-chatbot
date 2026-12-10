package com.hnp.privatechatbot.service.tika;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.channels.UnresolvedAddressException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * JDK {@link HttpClient}-backed implementation of {@link TikaClient} mirroring the
 * enterprise two-lane pattern from {@code file-management}.
 *
 * <p>Security &amp; reliability properties:
 * <ul>
 *   <li>Streams file bytes directly from disk with a known {@code Content-Length} — large PDFs are
 *       never buffered whole on the JVM heap.</li>
 *   <li>Never sends the user's raw filename to Tika; sends only a sanitized {@code document.<ext>}
 *       hint in {@code Content-Disposition}.</li>
 *   <li>Strips XHTML markup from error responses ({@link #extractSafeErrorSummary}) so partial
 *       document contents never leak into status messages or logs.</li>
 * </ul>
 */
@Component
public class HttpTikaClient implements TikaClient {

    private static final Pattern MEDIA_TYPE = Pattern.compile(
            "[a-z0-9][a-z0-9!#$&^_.+-]*/[a-z0-9][a-z0-9!#$&^_.+-]*");
    private static final Pattern EXTENSION = Pattern.compile("[a-z0-9]{1,16}");
    private static final int ERROR_BODY_BYTES = 2048;

    private final HttpClient http;
    private final URI textBase;
    private final URI ocrBase;
    private final Duration textTimeout;
    private final Duration ocrTimeout;

    @Autowired
    public HttpTikaClient(
            @Value("${app.tika.text-url:http://127.0.0.1:9998}") String textUrl,
            @Value("${app.tika.ocr-url:http://127.0.0.1:9999}") String ocrUrl,
            @Value("${app.tika.connect-timeout-seconds:5}") int connectTimeoutSeconds,
            @Value("${app.tika.text-timeout-seconds:310}") int textTimeoutSeconds,
            @Value("${app.tika.ocr-timeout-seconds:1830}") int ocrTimeoutSeconds) {
        this(
                parseUriOrNull(textUrl),
                parseUriOrNull(ocrUrl),
                Duration.ofSeconds(Math.max(1, connectTimeoutSeconds)),
                Duration.ofSeconds(Math.max(5, textTimeoutSeconds)),
                Duration.ofSeconds(Math.max(10, ocrTimeoutSeconds))
        );
    }

    /** Direct constructor used by deterministic unit tests with embedded JDK {@code HttpServer}. */
    public HttpTikaClient(URI textBase,
                          URI ocrBase,
                          Duration connectTimeout,
                          Duration textTimeout,
                          Duration ocrTimeout) {
        this.http = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(connectTimeout)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        this.textBase = textBase;
        this.ocrBase = ocrBase;
        this.textTimeout = textTimeout;
        this.ocrTimeout = ocrTimeout;
    }

    @Override
    public TikaReading read(Lane lane,
                            String preset,
                            Supplier<InputStream> body,
                            long size,
                            String contentType,
                            String extension,
                            long maxCharacters) throws IOException, InterruptedException {
        URI base = lane == Lane.OCR ? ocrBase : textBase;
        if (base == null) {
            throw new Unavailable("No URL configured for Tika " + lane + " container", null);
        }

        HttpRequest.Builder request = HttpRequest.newBuilder(TikaClient.endpoint(base, preset))
                .timeout(lane == Lane.OCR ? ocrTimeout : textTimeout)
                .header("Accept", "text/xml")
                .PUT(HttpRequest.BodyPublishers.fromPublisher(
                        HttpRequest.BodyPublishers.ofInputStream(body), size));

        String type = contentType == null ? "" : contentType.trim().toLowerCase(Locale.ROOT);
        if (MEDIA_TYPE.matcher(type).matches() && !"application/octet-stream".equals(type)) {
            request.header("Content-Type", type);
        }

        String ext = extension == null ? "" : extension.trim().toLowerCase(Locale.ROOT);
        if (EXTENSION.matcher(ext).matches()) {
            request.header("Content-Disposition", "attachment; filename=\"document." + ext + "\"");
        }

        HttpResponse<InputStream> response;
        try {
            response = http.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
        } catch (HttpConnectTimeoutException | ConnectException e) {
            throw new Unavailable("Tika " + lane + " container at " + base + " could not be reached", e);
        } catch (HttpTimeoutException e) {
            throw new IOException("Tika " + lane + " container timed out while reading document", e);
        } catch (UncheckedIOException e) {
            throw e.getCause();
        } catch (IOException e) {
            if (isConnectionFailure(e)) {
                throw new Unavailable("Tika " + lane + " container at " + base + " could not be reached", e);
            }
            throw e;
        }

        try (InputStream answer = response.body()) {
            int status = response.statusCode();
            if (status == 200) {
                return TikaReading.parse(answer, maxCharacters);
            }
            String summary = extractSafeErrorSummary(answer);
            if (status == 429) {
                throw new Unavailable("Tika " + lane + " container is busy (HTTP 429)", null);
            }
            if (status == 422 || status == 415) {
                throw new Refused("Tika could not parse document (HTTP " + status + ")" + summary);
            }
            throw new IOException("Tika " + lane + " container returned HTTP " + status + summary);
        }
    }

    /**
     * Reads up to 2 KB of an error body and drops it if it starts with XML/HTML markup so
     * partially extracted document text is never exposed in error messages.
     */
    static String extractSafeErrorSummary(InputStream answer) {
        if (answer == null) {
            return "";
        }
        try {
            String text = new String(answer.readNBytes(ERROR_BODY_BYTES), StandardCharsets.UTF_8)
                    .replaceAll("\\s+", " ")
                    .strip();
            if (text.startsWith("<")) {
                return "";
            }
            return text.isEmpty() ? "" : ": " + (text.length() > 200 ? text.substring(0, 200) : text);
        } catch (IOException e) {
            return "";
        }
    }

    private static URI parseUriOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return URI.create(raw.trim());
    }

    private static boolean isConnectionFailure(IOException e) {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof ConnectException
                    || cause instanceof UnresolvedAddressException
                    || cause instanceof UnknownHostException
                    || cause instanceof NoRouteToHostException) {
                return true;
            }
        }
        return false;
    }
}
