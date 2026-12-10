package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.entity.AppSetting;
import com.hnp.privatechatbot.repository.AppSettingRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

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

    private final AppSettingRepository repository;

    @Value("${app.quota.global-daily-tokens:0}")
    private long defaultGlobalDailyTokens = 0L;

    @Value("${app.quota.global-monthly-tokens:0}")
    private long defaultGlobalMonthlyTokens = 0L;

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
