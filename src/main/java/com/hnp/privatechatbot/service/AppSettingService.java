package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.entity.AppSetting;
import com.hnp.privatechatbot.repository.AppSettingRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;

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
    public static final String DEFAULT_BRAND_TITLE = "دستیار هوشمند سازمانی";
    public static final String DEFAULT_BRAND_SUBTITLE = "فضای کار و دانش سازمان";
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

    /** Visible product name, tagline, and whether a custom login mark is stored. */
    public record Brand(String title, String subtitle, boolean logo) {}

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
