package com.hnp.privatechatbot.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hnp.privatechatbot.util.OtpCryptoUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.net.InetAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Offline HTTP client dispatching signed OTP delivery requests to an organization-owned webhook
 * (such as an internal SMS gateway or local n8n workflow).
 *
 * <p>Security properties:
 * <ul>
 *   <li>Requires {@code https://} unless the target host is explicitly listed in {@code allowedHosts}.</li>
 *   <li>Disables HTTP redirects ({@link HttpClient.Redirect#NEVER}) and system proxies.</li>
 *   <li>Signs {@code timestamp + "." + rawJsonBody} with HMAC-SHA256 in {@code X-OTP-Signature}.</li>
 *   <li>Never logs the OTP code, full mobile number, or signing secret.</li>
 * </ul>
 */
@Service
@Slf4j
public class OtpWebhookClient {

    public static final String HEADER_TIMESTAMP = "X-OTP-Timestamp";
    public static final String HEADER_SIGNATURE = "X-OTP-Signature";
    public static final String HEADER_REQUEST_ID = "X-OTP-Request-Id";

    private static final ObjectMapper JSON = new ObjectMapper();

    /** Validated webhook delivery payload. */
    public record Payload(
            String requestId,
            String code,
            String mobile,
            String email,
            int expiresInSeconds,
            String purpose
    ) {}

    /** Result of a webhook delivery attempt. */
    public record DeliveryResult(boolean accepted, int statusCode, String reason) {}

    /**
     * Validates the configured target URL against scheme and internal host allowlist rules.
     *
     * @throws IllegalArgumentException when the URL is malformed or uses plain HTTP on a non-allowlisted host
     */
    public URI validateTargetUri(String rawUrl, String allowedHostsCsv) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new IllegalArgumentException("آدرس وب‌هوک OTP وارد نشده است");
        }
        URI uri;
        try {
            uri = URI.create(rawUrl.trim());
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("آدرس وب‌هوک OTP معتبر نیست");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        if (host.isBlank() || (!"https".equals(scheme) && !"http".equals(scheme))) {
            throw new IllegalArgumentException("آدرس وب‌هوک باید با http:// یا https:// شروع شود");
        }
        if (uri.getRawUserInfo() != null && !uri.getRawUserInfo().isBlank()) {
            throw new IllegalArgumentException("آدرس وب‌هوک نباید شامل نام کاربری یا رمز عبور باشد");
        }
        if (isLinkLocalOrUnspecifiedHost(host)) {
            throw new IllegalArgumentException("میزبان وب‌هوک مجاز نیست: " + host);
        }
        Set<String> allowlist = parseHosts(allowedHostsCsv);
        if (!allowlist.isEmpty() && !allowlist.contains(host)) {
            throw new IllegalArgumentException("میزبان وب‌هوک در فهرست میزبان‌های مجاز نیست: " + host);
        }
        if ("http".equals(scheme) && !allowlist.contains(host)) {
            throw new IllegalArgumentException("برای استفاده از HTTP بدون TLS، میزبان باید در فهرست میزبان‌های داخلی مجاز ثبت شود");
        }
        return uri;
    }

    /** Dispatches the signed JSON payload to the configured webhook endpoint. */
    public DeliveryResult send(AppSettingService.OtpWebhookSettings settings, Payload payload) {
        URI uri = validateTargetUri(settings.url(), settings.allowedHosts());
        int timeoutSeconds = Math.clamp(settings.timeoutSeconds(), 2, 30);

        Map<String, Object> bodyMap = new LinkedHashMap<>();
        bodyMap.put("requestId", payload.requestId());
        bodyMap.put("code", payload.code());
        if (payload.mobile() != null && !payload.mobile().isBlank()) {
            bodyMap.put("mobile", payload.mobile());
        }
        if (payload.email() != null && !payload.email().isBlank()) {
            bodyMap.put("email", payload.email());
        }
        bodyMap.put("expiresInSeconds", payload.expiresInSeconds());
        bodyMap.put("purpose", payload.purpose());

        String rawBody;
        try {
            rawBody = JSON.writeValueAsString(bodyMap);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed serializing OTP webhook payload", ex);
        }

        String timestamp = String.valueOf(Instant.now().getEpochSecond());
        HttpRequest.Builder reqBuilder = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(timeoutSeconds))
                .header("Content-Type", "application/json; charset=utf-8")
                .header(HEADER_TIMESTAMP, timestamp)
                .header(HEADER_REQUEST_ID, payload.requestId())
                .POST(HttpRequest.BodyPublishers.ofString(rawBody, StandardCharsets.UTF_8));

        if (settings.secret() != null && !settings.secret().isEmpty()) {
            String sig = OtpCryptoUtil.hmacSha256Hex(
                    settings.secret().getBytes(StandardCharsets.UTF_8),
                    timestamp + "." + rawBody);
            reqBuilder.header(HEADER_SIGNATURE, "sha256=" + sig);
        }

        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(Math.min(5, timeoutSeconds)))
                .followRedirects(HttpClient.Redirect.NEVER)
                .proxy(ProxySelector.of(null))
                .build();

        try {
            HttpResponse<Void> response = client.send(reqBuilder.build(), HttpResponse.BodyHandlers.discarding());
            int status = response.statusCode();
            boolean ok = status >= 200 && status < 300;
            if (!ok) {
                log.warn("OTP webhook rejected delivery: requestId={}, purpose={}, status={}",
                        payload.requestId(), payload.purpose(), status);
                return new DeliveryResult(false, status, "HTTP " + status);
            }
            log.info("OTP webhook accepted delivery: requestId={}, purpose={}, status={}",
                    payload.requestId(), payload.purpose(), status);
            return new DeliveryResult(true, status, "OK");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            log.warn("OTP webhook interrupted: requestId={}, purpose={}", payload.requestId(), payload.purpose());
            return new DeliveryResult(false, 0, "Interrupted");
        } catch (Exception ex) {
            log.warn("OTP webhook unreachable: requestId={}, purpose={}, error={}",
                    payload.requestId(), payload.purpose(), ex.getClass().getSimpleName());
            return new DeliveryResult(false, 0, ex.getClass().getSimpleName());
        }
    }

    /** Blocks cloud metadata / link-local (169.254.0.0/16, fe80::/10) and unspecified (0.0.0.0, ::) targets. */
    private static boolean isLinkLocalOrUnspecifiedHost(String host) {
        String clean = host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
        if ("0.0.0.0".equals(clean) || "::".equals(clean) || clean.startsWith("169.254.")) {
            return true;
        }
        try {
            InetAddress addr = InetAddress.getByName(clean);
            return addr.isLinkLocalAddress() || addr.isAnyLocalAddress() || addr.isMulticastAddress();
        } catch (Exception ignored) {
            return false;
        }
    }

    private static Set<String> parseHosts(String csv) {
        if (csv == null || csv.isBlank()) {
            return Set.of();
        }
        return Arrays.stream(csv.split("[,\\s]+"))
                .map(s -> s.trim().toLowerCase(Locale.ROOT))
                .filter(s -> !s.isBlank())
                .collect(Collectors.toSet());
    }
}
