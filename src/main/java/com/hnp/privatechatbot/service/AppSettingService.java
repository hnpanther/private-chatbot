package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.entity.AppSetting;
import com.hnp.privatechatbot.repository.AppSettingRepository;
import com.hnp.privatechatbot.util.OtpCryptoUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.Base64;

/**
 * Provides typed read/write access to runtime-editable global system settings stored in {@code app_settings}.
 *
 * <p>Falls back to {@code application.properties} defaults when a key has not yet been customized in the UI.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class AppSettingService {

    public static final String KEY_GLOBAL_DAILY_TOKEN_LIMIT = "quota.global.daily-tokens";
    public static final String KEY_GLOBAL_MONTHLY_TOKEN_LIMIT = "quota.global.monthly-tokens";
    public static final String KEY_ATTACHMENT_RETENTION_DAYS = "attachments.retention-days";
    /** Ten years. Larger values are almost certainly a typing mistake. */
    public static final int MAX_RETENTION_DAYS = 3_650;
    public static final String KEY_BRAND_TITLE = "brand.title";
    public static final String KEY_BRAND_SUBTITLE = "brand.subtitle";
    public static final String KEY_BRAND_LOGO = "brand.logo";
    public static final String KEY_OTP_ENABLED = "otp.webhook.enabled";
    public static final String KEY_OTP_URL = "otp.webhook.url";
    public static final String KEY_OTP_SECRET = "otp.webhook.secret";
    public static final String KEY_OTP_TIMEOUT_SECONDS = "otp.webhook.timeout-seconds";
    public static final String KEY_OTP_ALLOWED_HOSTS = "otp.webhook.allowed-hosts";
    public static final String DEFAULT_BRAND_TITLE = "دستیار هوشمند سازمانی";
    public static final String DEFAULT_BRAND_SUBTITLE = "فضای کار و دانش سازمان";
    public static final int DEFAULT_OTP_TIMEOUT_SECONDS = 10;
    private static final int TITLE_LIMIT = 80;
    private static final int SUBTITLE_LIMIT = 140;
    private static final int LOGO_BYTES = 1_000_000;

    private final AppSettingRepository repository;

    @Value("${app.quota.global-daily-tokens:0}")
    private long defaultGlobalDailyTokens = 0L;

    @Value("${app.quota.global-monthly-tokens:0}")
    private long defaultGlobalMonthlyTokens = 0L;

    @Value("${app.chat.attachment.retention-days:0}")
    private int defaultAttachmentRetentionDays = 0;

    @Value("${app.storage.data-dir:./data}")
    private String dataDir = "./data";

    @Value("${app.otp.encryption-key:}")
    private String configuredOtpEncryptionKey = "";

    private volatile byte[] cachedOtpKey32;

    /** Visible product name, tagline, and whether a custom login mark is stored. */
    public record Brand(String title, String subtitle, boolean logo) {}

    /**
     * Runtime configuration for the Phase 14 OTP webhook.
     * {@code secret} is decrypted only in memory for HMAC signing and must never be rendered in HTML or logs.
     */
    public record OtpWebhookSettings(
            boolean enabled,
            String url,
            String secret,
            boolean hasSecret,
            int timeoutSeconds,
            String allowedHosts
    ) {}

    /**
     * Returns the global default daily token limit per user.
     * Values {@code <= 0} indicate no global daily limit is active.
     */
    @Transactional(readOnly = true)
    public long getGlobalDailyTokenLimit() {
        return repository.findBySettingKey(KEY_GLOBAL_DAILY_TOKEN_LIMIT)
                .map(s -> parseLongOrDefault(s.getSettingValue(), defaultGlobalDailyTokens))
                .orElse(defaultGlobalDailyTokens);
    }

    /**
     * Returns the global default 30-day rolling monthly token limit per user.
     * Values {@code <= 0} indicate no global monthly limit is active.
     */
    @Transactional(readOnly = true)
    public long getGlobalMonthlyTokenLimit() {
        return repository.findBySettingKey(KEY_GLOBAL_MONTHLY_TOKEN_LIMIT)
                .map(s -> parseLongOrDefault(s.getSettingValue(), defaultGlobalMonthlyTokens))
                .orElse(defaultGlobalMonthlyTokens);
    }

    /** Days a private chat file is kept after upload. Zero keeps files until somebody deletes them. */
    @Transactional(readOnly = true)
    public int getAttachmentRetentionDays() {
        long days = repository.findBySettingKey(KEY_ATTACHMENT_RETENTION_DAYS)
                .map(s -> parseLongOrDefault(s.getSettingValue(), defaultAttachmentRetentionDays))
                .orElse((long) defaultAttachmentRetentionDays);
        return (int) Math.clamp(days, 0, MAX_RETENTION_DAYS);
    }

    /** Rejects an invalid period instead of correcting it, because a wrong value deletes files. */
    @Transactional
    public void updateAttachmentRetentionDays(int days, String actorUsername) {
        if (days < 0 || days > MAX_RETENTION_DAYS) {
            throw new IllegalArgumentException("مدت نگهداری باید بین ۰ تا ۳۶۵۰ روز باشد");
        }
        upsert(KEY_ATTACHMENT_RETENTION_DAYS, String.valueOf(days), actorUsername);
        log.info("Updated attachment retention by {}: days={}", actorUsername, days);
    }

    /** Current product name and tagline. Missing values stay at the built-in Persian defaults. */
    @Transactional(readOnly = true)
    public Brand brand() {
        return new Brand(
                text(KEY_BRAND_TITLE, DEFAULT_BRAND_TITLE),
                text(KEY_BRAND_SUBTITLE, DEFAULT_BRAND_SUBTITLE),
                logoFile().isFile());
    }

    /**
     * Stores the product name and tagline. A blank value returns to the built-in default.
     * An uploaded image replaces the login and navigation mark. {@code removeLogo} deletes that file.
     */
    @Transactional
    public void updateBrand(String title, String subtitle, byte[] logo, boolean removeLogo, String actorUsername)
            throws IOException {
        upsert(KEY_BRAND_TITLE, bounded(title, DEFAULT_BRAND_TITLE, TITLE_LIMIT, "عنوان"), actorUsername);
        upsert(KEY_BRAND_SUBTITLE, bounded(subtitle, DEFAULT_BRAND_SUBTITLE, SUBTITLE_LIMIT, "زیرعنوان"), actorUsername);
        if (removeLogo) {
            Files.deleteIfExists(logoFile().toPath());
            upsert(KEY_BRAND_LOGO, "", actorUsername);
        } else if (logo != null && logo.length > 0) {
            if (logo.length > LOGO_BYTES) {
                throw new IllegalArgumentException("حجم لوگو باید کمتر از یک مگابایت باشد");
            }
            try {
                ChatImageGuard.measure(new java.io.ByteArrayInputStream(logo), new ChatImageGuard.Limits(1024, 1_048_576));
            } catch (IOException ex) {
                throw new IllegalArgumentException(ChatImageGuard.UNREADABLE);
            }
            byte[] png;
            try {
                png = ChatImageGuard.workingPng(logo, 512);
            } catch (IOException ex) {
                throw new IllegalArgumentException(ChatImageGuard.UNREADABLE);
            }
            Path path = logoFile().toPath();
            Files.createDirectories(path.getParent());
            Files.write(path, png);
            upsert(KEY_BRAND_LOGO, "png", actorUsername);
        }
        log.info("Updated product brand by {}", actorUsername);
    }

    /** PNG bytes of the custom mark, or null when the installation still uses the built-in icon. */
    public byte[] logoBytes() {
        java.io.File file = logoFile();
        if (!file.isFile()) {
            return null;
        }
        try {
            return Files.readAllBytes(file.toPath());
        } catch (IOException ex) {
            log.warn("Custom brand logo could not be read");
            return null;
        }
    }

    private java.io.File logoFile() {
        return Path.of(dataDir == null ? "./data" : dataDir).resolve("brand").resolve("logo.png").toFile();
    }

    private String text(String key, String fallback) {
        return repository.findBySettingKey(key)
                .map(AppSetting::getSettingValue)
                .filter(value -> value != null && !value.isBlank())
                .orElse(fallback);
    }

    private static String bounded(String raw, String fallback, int limit, String label) {
        String value = raw == null ? "" : raw.replaceAll("[\\p{Cntrl}]", " ").strip();
        if (value.isEmpty()) {
            return fallback;
        }
        if (value.length() > limit) {
            throw new IllegalArgumentException(label + " طولانی‌تر از حد مجاز است");
        }
        return value;
    }

    /** Updates global token quota settings from the Admin Settings UI. */
    @Transactional
    public void updateGlobalTokenLimits(Long dailyLimit, Long monthlyLimit, String actorUsername) {
        long safeDaily = dailyLimit != null && dailyLimit > 0 ? dailyLimit : 0L;
        long safeMonthly = monthlyLimit != null && monthlyLimit > 0 ? monthlyLimit : 0L;

        upsert(KEY_GLOBAL_DAILY_TOKEN_LIMIT, String.valueOf(safeDaily), actorUsername);
        upsert(KEY_GLOBAL_MONTHLY_TOKEN_LIMIT, String.valueOf(safeMonthly), actorUsername);

        log.info("Updated global token limits by {}: daily={}, monthly={}",
                actorUsername, safeDaily, safeMonthly);
    }

    /** Reads the current OTP webhook configuration, decrypting the signing secret in memory. */
    @Transactional(readOnly = true)
    public OtpWebhookSettings getOtpWebhookSettings() {
        boolean enabled = "true".equalsIgnoreCase(rawSetting(KEY_OTP_ENABLED, "false"));
        String url = rawSetting(KEY_OTP_URL, "");
        String encryptedSecret = rawSetting(KEY_OTP_SECRET, "");
        String secret = "";
        boolean hasSecret = !encryptedSecret.isBlank();
        if (hasSecret) {
            try {
                secret = OtpCryptoUtil.decryptSecret(otpKey32(), encryptedSecret);
            } catch (RuntimeException ex) {
                log.warn("Stored OTP webhook secret could not be decrypted; re-save secret in admin settings");
            }
        }
        int timeout = (int) Math.clamp(
                parseLongOrDefault(rawSetting(KEY_OTP_TIMEOUT_SECONDS, ""), DEFAULT_OTP_TIMEOUT_SECONDS),
                2, 30);
        String allowedHosts = rawSetting(KEY_OTP_ALLOWED_HOSTS, "localhost,127.0.0.1");
        return new OtpWebhookSettings(enabled, url, secret, hasSecret, timeout, allowedHosts);
    }

    /**
     * Persists OTP webhook settings from {@code /admin/settings}.
     * When {@code rawSecret} is blank and {@code clearSecret} is false, any existing secret is retained.
     */
    @Transactional
    public void updateOtpWebhookSettings(boolean enabled, String url, String rawSecret, boolean clearSecret,
                                         Integer timeoutSeconds, String allowedHosts, String actorUsername) {
        String cleanUrl = url == null ? "" : url.trim();
        String cleanHosts = allowedHosts == null ? "" : allowedHosts.trim();
        int safeTimeout = (int) Math.clamp(timeoutSeconds == null ? DEFAULT_OTP_TIMEOUT_SECONDS : timeoutSeconds, 2, 30);

        upsert(KEY_OTP_ENABLED, String.valueOf(enabled), actorUsername);
        upsert(KEY_OTP_URL, cleanUrl, actorUsername);
        upsert(KEY_OTP_TIMEOUT_SECONDS, String.valueOf(safeTimeout), actorUsername);
        upsert(KEY_OTP_ALLOWED_HOSTS, cleanHosts, actorUsername);

        if (clearSecret) {
            upsert(KEY_OTP_SECRET, "", actorUsername);
        } else if (rawSecret != null && !rawSecret.isBlank()) {
            String encrypted = OtpCryptoUtil.encryptSecret(otpKey32(), rawSecret.trim());
            upsert(KEY_OTP_SECRET, encrypted, actorUsername);
        }
        log.info("Updated OTP webhook settings by {}: enabled={}, timeoutSeconds={}",
                actorUsername, enabled, safeTimeout);
    }

    /** Keyed HMAC secret derived from the installation's OTP master key for hashing 6-digit OTP challenges. */
    public byte[] otpHashKey() {
        return OtpCryptoUtil.deriveKey32("otp-challenge-hmac:" + Base64.getEncoder().encodeToString(otpKey32()));
    }

    private byte[] otpKey32() {
        byte[] cached = cachedOtpKey32;
        if (cached != null) {
            return cached;
        }
        synchronized (this) {
            if (cachedOtpKey32 != null) {
                return cachedOtpKey32;
            }
            if (configuredOtpEncryptionKey != null && !configuredOtpEncryptionKey.isBlank()) {
                cachedOtpKey32 = OtpCryptoUtil.deriveKey32(configuredOtpEncryptionKey.trim());
                return cachedOtpKey32;
            }
            Path keyPath = Path.of(dataDir == null ? "./data" : dataDir).resolve("security").resolve("otp.key");
            try {
                if (Files.isRegularFile(keyPath)) {
                    String stored = Files.readString(keyPath).trim();
                    byte[] decoded = Base64.getDecoder().decode(stored);
                    if (decoded.length == 32) {
                        cachedOtpKey32 = decoded;
                        return cachedOtpKey32;
                    }
                }
                byte[] generated = new byte[32];
                new SecureRandom().nextBytes(generated);
                Files.createDirectories(keyPath.getParent());
                Files.writeString(keyPath, Base64.getEncoder().encodeToString(generated));
                cachedOtpKey32 = generated;
            } catch (Exception ex) {
                log.warn("Could not persist OTP key file under data-dir; using ephemeral session key");
                byte[] fallback = new byte[32];
                new SecureRandom().nextBytes(fallback);
                cachedOtpKey32 = fallback;
            }
            return cachedOtpKey32;
        }
    }

    private String rawSetting(String key, String fallback) {
        return repository.findBySettingKey(key)
                .map(AppSetting::getSettingValue)
                .orElse(fallback);
    }

    private void upsert(String key, String value, String actorUsername) {
        AppSetting setting = repository.findBySettingKey(key)
                .orElseGet(() -> new AppSetting(key, value));
        setting.setSettingValue(value);
        setting.setUpdatedBy(actorUsername);
        setting.setUpdatedAt(LocalDateTime.now());
        repository.save(setting);
    }

    private static long parseLongOrDefault(String raw, long fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
