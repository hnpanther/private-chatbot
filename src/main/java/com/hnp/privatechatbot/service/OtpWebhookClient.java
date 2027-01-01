package com.hnp.privatechatbot.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hnp.privatechatbot.util.OtpCryptoUtil;
import com.hnp.privatechatbot.util.OutboundAddress;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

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

    /** Shared HTTP/1.1 client reused across OTP/notification bursts so concurrent logins avoid socket/thread churn. */
    private final HttpClient sharedClient = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER)
            .proxy(ProxySelector.of(null))
            .build();

    @jakarta.annotation.PreDestroy
    void closeClient() {
        sharedClient.close();
    }

    /** Validated webhook delivery payload for OTP codes. */
    public record Payload(
            String requestId,
            String code,
            String mobile,
            String email,
            int expiresInSeconds,
            String purpose
    ) {}

    /** Validated webhook delivery payload for plain-text SMS notifications (e.g., account activation). */
    public record NotificationPayload(
            String requestId,
            String mobile,
            String message,
            String companyName,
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
        URI uri = OutboundAddress.parse(rawUrl, "آدرس وب‌هوک OTP");
        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        Set<String> allowlist = OutboundAddress.hosts(allowedHostsCsv);
        if (!allowlist.isEmpty() && !allowlist.contains(host)) {
            throw new IllegalArgumentException("میزبان وب‌هوک در فهرست میزبان‌های مجاز نیست: " + host);
        }
        if (allowlist.isEmpty() && OutboundAddress.isLoopback(host)) {
            throw new IllegalArgumentException("برای وب‌هوک روی همین سرور، میزبان باید در فهرست میزبان‌های داخلی مجاز ثبت شود");
        }
        if ("http".equals(scheme) && !allowlist.contains(host)) {
            throw new IllegalArgumentException("برای استفاده از HTTP بدون TLS، میزبان باید در فهرست میزبان‌های داخلی مجاز ثبت شود");
        }
        return uri;
    }

    /** Dispatches a signed OTP JSON payload to the configured webhook endpoint. */
    public DeliveryResult send(AppSettingService.OtpWebhookSettings settings, Payload payload) {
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
        return dispatchJson(settings, payload.requestId(), payload.purpose(), bodyMap);
    }

    /** Dispatches a signed SMS notification JSON payload (e.g., account activation) to the configured webhook. */
    public DeliveryResult sendNotification(AppSettingService.OtpWebhookSettings settings, NotificationPayload payload) {
        Map<String, Object> bodyMap = new LinkedHashMap<>();
        bodyMap.put("requestId", payload.requestId());
        bodyMap.put("type", "NOTIFICATION");
        bodyMap.put("purpose", payload.purpose());
        bodyMap.put("mobile", payload.mobile());
        bodyMap.put("message", payload.message());
        if (payload.companyName() != null && !payload.companyName().isBlank()) {
            bodyMap.put("companyName", payload.companyName());
        }
        return dispatchJson(settings, payload.requestId(), payload.purpose(), bodyMap);
    }

    private DeliveryResult dispatchJson(AppSettingService.OtpWebhookSettings settings,
                                        String requestId,
                                        String purpose,
                                        Map<String, Object> bodyMap) {
        // Fail closed when a configured signing secret cannot be decrypted — never downgrade to unsigned delivery (A08).
        if (settings.secretUnreadable()) {
            log.error("Refusing OTP webhook dispatch: configured signing secret is unreadable (requestId={})", requestId);
            return new DeliveryResult(false, 0, "کلید امضای وب‌هوک قابل رمزگشایی نیست؛ لطفاً در تنظیمات سامانه دوباره ذخیره کنید.");
        }
        URI uri = validateTargetUri(settings.url(), settings.allowedHosts());
        int timeoutSeconds = Math.clamp(settings.timeoutSeconds(), 2, 30);

        String rawBody;
        try {
            rawBody = JSON.writeValueAsString(bodyMap);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed serializing webhook payload", ex);
        }

        String timestamp = String.valueOf(Instant.now().getEpochSecond());
        HttpRequest.Builder reqBuilder = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(timeoutSeconds))
                .header("Content-Type", "application/json; charset=utf-8")
                .header(HEADER_TIMESTAMP, timestamp)
                .header(HEADER_REQUEST_ID, requestId)
                .POST(HttpRequest.BodyPublishers.ofString(rawBody, StandardCharsets.UTF_8));

        if (settings.secret() != null && !settings.secret().isEmpty()) {
            String sig = OtpCryptoUtil.hmacSha256Hex(
                    settings.secret().getBytes(StandardCharsets.UTF_8),
                    timestamp + "." + rawBody);
            reqBuilder.header(HEADER_SIGNATURE, "sha256=" + sig);
        }

        // Force HTTP/1.1 via shared client so plain-HTTP webhooks never hang on h2c Upgrade headers or spawn per-call pools.
        try {
            HttpResponse<Void> response = sharedClient.send(reqBuilder.build(), HttpResponse.BodyHandlers.discarding());
            int status = response.statusCode();
            boolean ok = status >= 200 && status < 300;
            if (!ok) {
                log.warn("Webhook rejected delivery: requestId={}, purpose={}, status={}", requestId, purpose, status);
                return new DeliveryResult(false, status, "HTTP " + status);
            }
            log.info("Webhook accepted delivery: requestId={}, purpose={}, status={}", requestId, purpose, status);
            return new DeliveryResult(true, status, "OK");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            log.warn("Webhook interrupted: requestId={}, purpose={}", requestId, purpose);
            return new DeliveryResult(false, 0, "Interrupted");
        } catch (Exception ex) {
            log.warn("Webhook unreachable: requestId={}, purpose={}, error={}, detail={}",
                    requestId, purpose, ex.getClass().getSimpleName(), ex.getMessage());
            return new DeliveryResult(false, 0, ex.getClass().getSimpleName());
        }
    }
}
