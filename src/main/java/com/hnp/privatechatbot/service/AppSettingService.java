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
    public static final String KEY_CHAT_ARCHIVE_RETENTION_DAYS = "chat.archive.retention-days";
    public static final String KEY_EMBEDDING_FINGERPRINT = "rag.embedding.fingerprint";
    /** Ten years. Larger values are almost certainly a typing mistake. */
    public static final int MAX_RETENTION_DAYS = 3_650;
    public static final String KEY_BRAND_TITLE = "brand.title";
    public static final String KEY_BRAND_SUBTITLE = "brand.subtitle";
    public static final String KEY_BRAND_COMPANY_NAME = "brand.company-name";
    public static final String KEY_BRAND_LOGO = "brand.logo";
    public static final String KEY_OTP_ENABLED = "otp.webhook.enabled";
    public static final String KEY_OTP_MOBILE_LOGIN_ENABLED = "otp.webhook.mobile-login-enabled";
    public static final String KEY_OTP_URL = "otp.webhook.url";
    public static final String KEY_OTP_SECRET = "otp.webhook.secret";
    public static final String KEY_OTP_TIMEOUT_SECONDS = "otp.webhook.timeout-seconds";
    public static final String KEY_OTP_ALLOWED_HOSTS = "otp.webhook.allowed-hosts";
    public static final String KEY_PUBLIC_ENABLED = "public.chat.enabled";
    public static final String KEY_PUBLIC_SESSION_TOKENS = "public.chat.session-token-limit";
    public static final String KEY_PUBLIC_GLOBAL_DAILY_TOKENS = "public.chat.global-daily-token-limit";
    public static final String KEY_PUBLIC_BOT_DAILY_TOKENS = "public.chat.bot-daily-token-limit";
    public static final String KEY_PUBLIC_IP_RATE_PER_HOUR = "public.chat.ip-requests-per-hour";
    public static final String KEY_PUBLIC_MAX_CONCURRENT = "public.chat.max-concurrent";
    public static final String KEY_PUBLIC_MAX_MESSAGE_CHARS = "public.chat.max-message-chars";
    public static final String KEY_PUBLIC_MAX_OUTPUT_TOKENS = "public.chat.max-output-tokens";
    public static final String KEY_PUBLIC_MAX_HISTORY_TURNS = "public.chat.max-history-turns";
    public static final String DEFAULT_BRAND_TITLE = "دستیار هوشمند سازمانی";
    public static final String DEFAULT_BRAND_SUBTITLE = "فضای کار و دانش سازمان";
    public static final int DEFAULT_OTP_TIMEOUT_SECONDS = 10;
    public static final long DEFAULT_PUBLIC_SESSION_TOKENS = 8_000L;
    public static final long DEFAULT_PUBLIC_GLOBAL_DAILY_TOKENS = 200_000L;
    public static final long DEFAULT_PUBLIC_BOT_DAILY_TOKENS = 50_000L;
    public static final int DEFAULT_PUBLIC_IP_RATE_PER_HOUR = 20;
    public static final int DEFAULT_PUBLIC_MAX_CONCURRENT = 3;
    public static final int DEFAULT_PUBLIC_MAX_MESSAGE_CHARS = 2_000;
    public static final int DEFAULT_PUBLIC_MAX_OUTPUT_TOKENS = 1_024;
    public static final int DEFAULT_PUBLIC_MAX_HISTORY_TURNS = 6;
    private static final int TITLE_LIMIT = 80;
    private static final int SUBTITLE_LIMIT = 140;
    private static final int COMPANY_NAME_LIMIT = 140;
    private static final int LOGO_BYTES = 1_000_000;

    private final AppSettingRepository repository;

    @Value("${app.quota.global-daily-tokens:0}")
    private long defaultGlobalDailyTokens = 0L;

    @Value("${app.quota.global-monthly-tokens:0}")
    private long defaultGlobalMonthlyTokens = 0L;

    @Value("${app.chat.attachment.retention-days:0}")
    private int defaultAttachmentRetentionDays = 0;

    /**
     * Default retention period (in days) for user-deleted conversations kept in the admin-only archive:
     * {@code 0} = hard-delete immediately on user delete; {@code -1} = retain indefinitely (never purge);
     * {@code N >= 1} = keep up to N days and permanently purge expired entries in the nightly job.
     */
    @Value("${app.chat.archive.retention-days:30}")
    private int defaultChatArchiveRetentionDays = 30;

    @Value("${app.storage.data-dir:./data}")
    private String dataDir = "./data";

    @Value("${app.otp.encryption-key:}")
    private String configuredOtpEncryptionKey = "";

    /**
     * Deployment-level hard switch ({@code app.public-chat.enabled}, default {@code false}).
     * When false, public unauthenticated chatbots are completely disabled and cannot be enabled by any admin.
     */
    @Value("${app.public-chat.enabled:false}")
    private boolean publicChatFeatureAllowed = false;

    @Value("${app.embedding.provider:OPENAI_COMPATIBLE}")
    private String configuredEmbeddingProvider = "OPENAI_COMPATIBLE";

    @Value("${spring.ai.openai.embedding.model:text-embedding-ada-002}")
    private String configuredOpenAiEmbeddingModel = "text-embedding-ada-002";

    @Value("${app.embedding.ollama.model:nomic-embed-text}")
    private String configuredOllamaEmbeddingModel = "nomic-embed-text";

    @Value("${spring.ai.vectorstore.pgvector.dimensions:1024}")
    private int configuredEmbeddingDimensions = 1024;

    /** Snapshot comparing the active runtime embedding configuration against the last indexed fingerprint. */
    public record EmbeddingStatus(String activeFingerprint, String recordedFingerprint, boolean mismatch) {}

    /** Builds the normalized fingerprint of the currently configured embedding provider, model, and width. */
    public String currentEmbeddingFingerprint() {
        String provider = configuredEmbeddingProvider == null ? "OPENAI_COMPATIBLE" : configuredEmbeddingProvider.trim().toUpperCase();
        String model = "OLLAMA".equals(provider) ? configuredOllamaEmbeddingModel : configuredOpenAiEmbeddingModel;
        String safeModel = model == null ? "" : model.trim();
        return provider + "|" + safeModel + "|" + configuredEmbeddingDimensions;
    }

    /**
     * Checks whether the active embedding configuration differs from the recorded fingerprint.
     * On first initialization with no recorded fingerprint, seeds the current fingerprint cleanly.
     */
    @Transactional
    public EmbeddingStatus checkEmbeddingFingerprint(boolean hasIndexedDocuments) {
        String current = currentEmbeddingFingerprint();
        String recorded = rawSetting(KEY_EMBEDDING_FINGERPRINT, "");
        if (recorded.isBlank()) {
            if (!hasIndexedDocuments) {
                upsert(KEY_EMBEDDING_FINGERPRINT, current, "system");
                return new EmbeddingStatus(current, current, false);
            }
            // Existing indexed corpus prior to fingerprint tracking: seed once without false alarm.
            upsert(KEY_EMBEDDING_FINGERPRINT, current, "system");
            return new EmbeddingStatus(current, current, false);
        }
        return new EmbeddingStatus(current, recorded, !current.equals(recorded));
    }

    /** Records the active embedding fingerprint after a full re-index has been triggered by an administrator. */
    @Transactional
    public void recordCurrentEmbeddingFingerprint(String updatedBy) {
        upsert(KEY_EMBEDDING_FINGERPRINT, currentEmbeddingFingerprint(), updatedBy);
    }

    private volatile byte[] cachedOtpKey32;

    /** Visible product name, tagline, official company/organization name, and custom login mark flag. */
    public record Brand(String title, String subtitle, String companyName, boolean logo) {
        public Brand(String title, String subtitle, boolean logo) {
            this(title, subtitle, "", logo);
        }
    }

    /**
     * Runtime configuration for the Phase 14 OTP webhook.
     * {@code secret} is decrypted only in memory for HMAC signing and must never be rendered in HTML or logs.
     */
    public record OtpWebhookSettings(
            boolean enabled,
            boolean mobileLoginEnabled,
            String url,
            String secret,
            boolean hasSecret,
            int timeoutSeconds,
            String allowedHosts,
            boolean secretUnreadable
    ) {
        public OtpWebhookSettings(boolean enabled, boolean mobileLoginEnabled, String url,
                                  String secret, boolean hasSecret, int timeoutSeconds, String allowedHosts) {
            this(enabled, mobileLoginEnabled, url, secret, hasSecret, timeoutSeconds, allowedHosts, false);
        }
    }

    /**
     * Global safety and quota limits governing all isolated public (unauthenticated) chatbots.
     * Zero on a token cap disables that cap; rate, concurrency, and length limits stay strictly bounded.
     */
    public record PublicChatSettings(
            boolean enabled,
            long sessionTokenLimit,
            long globalDailyTokenLimit,
            long defaultBotDailyTokenLimit,
            int ipRequestsPerHour,
            int maxConcurrentRequests,
            int maxMessageChars,
            int maxOutputTokens,
            int maxHistoryTurns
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

    /**
     * Retention policy in days for deleted conversations archived for {@code ROLE_ADMIN} review:
     * {@code 0} deletes immediately, {@code -1} retains forever, and {@code 1..3650} purges nightly after N days.
     */
    @Transactional(readOnly = true)
    public int getChatArchiveRetentionDays() {
        long days = repository.findBySettingKey(KEY_CHAT_ARCHIVE_RETENTION_DAYS)
                .map(s -> parseLongOrDefault(s.getSettingValue(), defaultChatArchiveRetentionDays))
                .orElse((long) defaultChatArchiveRetentionDays);
        if (days < 0) {
            return -1;
        }
        return (int) Math.clamp(days, 0, MAX_RETENTION_DAYS);
    }

    /**
     * Updates the archived conversation retention policy from {@code /admin/settings}.
     * Rejects invalid numbers below {@code -1} or above {@value #MAX_RETENTION_DAYS}.
     */
    @Transactional
    public void updateChatArchiveRetentionDays(int days, String actorUsername) {
        if (days < -1 || days > MAX_RETENTION_DAYS) {
            throw new IllegalArgumentException("مدت نگهداری آرشیو باید ۱- (نامحدود)، ۰ (حذف فوری) یا عددی بین ۱ تا ۳۶۵۰ روز باشد");
        }
        upsert(KEY_CHAT_ARCHIVE_RETENTION_DAYS, String.valueOf(days), actorUsername);
        log.info("Updated chat archive retention by {}: days={}", actorUsername, days);
    }

    /** Current product name, tagline, and official company name. Missing values stay at the built-in Persian defaults. */
    @Transactional(readOnly = true)
    public Brand brand() {
        return new Brand(
                text(KEY_BRAND_TITLE, DEFAULT_BRAND_TITLE),
                text(KEY_BRAND_SUBTITLE, DEFAULT_BRAND_SUBTITLE),
                text(KEY_BRAND_COMPANY_NAME, ""),
                logoFile().isFile());
    }

    /** Backward-compatible overload preserving the current official company name. */
    @Transactional
    public void updateBrand(String title, String subtitle, byte[] logo, boolean removeLogo, String actorUsername)
            throws IOException {
        updateBrand(title, subtitle, text(KEY_BRAND_COMPANY_NAME, ""), logo, removeLogo, actorUsername);
    }

    /**
     * Stores the product name, tagline, and optional official company/organization name.
     * Blank title/subtitle return to the built-in defaults; a blank company name clears it.
     * An uploaded image replaces the login and navigation mark. {@code removeLogo} deletes that file.
     */
    @Transactional
    public void updateBrand(String title, String subtitle, String companyName, byte[] logo, boolean removeLogo, String actorUsername)
            throws IOException {
        upsert(KEY_BRAND_TITLE, bounded(title, DEFAULT_BRAND_TITLE, TITLE_LIMIT, "عنوان"), actorUsername);
        upsert(KEY_BRAND_SUBTITLE, bounded(subtitle, DEFAULT_BRAND_SUBTITLE, SUBTITLE_LIMIT, "زیرعنوان"), actorUsername);
        upsert(KEY_BRAND_COMPANY_NAME, bounded(companyName, "", COMPANY_NAME_LIMIT, "عنوان رسمی شرکت"), actorUsername);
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
        if ((dailyLimit != null && dailyLimit < 0) || (monthlyLimit != null && monthlyLimit < 0)) {
            throw new IllegalArgumentException("سقف توکن نمی‌تواند منفی باشد. صفر یعنی بدون سقف.");
        }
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
        boolean mobileLoginEnabled = enabled
                && "true".equalsIgnoreCase(rawSetting(KEY_OTP_MOBILE_LOGIN_ENABLED, "false"));
        String url = rawSetting(KEY_OTP_URL, "");
        String encryptedSecret = rawSetting(KEY_OTP_SECRET, "");
        String secret = "";
        boolean hasSecret = !encryptedSecret.isBlank();
        boolean secretUnreadable = false;
        if (hasSecret) {
            try {
                secret = OtpCryptoUtil.decryptSecret(otpKey32(), encryptedSecret);
            } catch (RuntimeException ex) {
                secretUnreadable = true;
                log.error("Stored OTP webhook secret could not be decrypted; refusing unsigned dispatch until re-saved (A08)");
            }
        }
        int timeout = (int) Math.clamp(
                parseLongOrDefault(rawSetting(KEY_OTP_TIMEOUT_SECONDS, ""), DEFAULT_OTP_TIMEOUT_SECONDS),
                2, 30);
        String allowedHosts = rawSetting(KEY_OTP_ALLOWED_HOSTS, "localhost,127.0.0.1");
        return new OtpWebhookSettings(enabled, mobileLoginEnabled, url, secret, hasSecret, timeout, allowedHosts, secretUnreadable);
    }

    /**
     * Persists OTP webhook settings from {@code /admin/settings}.
     * When {@code rawSecret} is blank and {@code clearSecret} is false, any existing secret is retained.
     */
    @Transactional
    public void updateOtpWebhookSettings(boolean enabled, boolean mobileLoginEnabled, String url,
                                         String rawSecret, boolean clearSecret,
                                         Integer timeoutSeconds, String allowedHosts, String actorUsername) {
        String cleanUrl = url == null ? "" : url.trim();
        String cleanHosts = allowedHosts == null ? "" : allowedHosts.trim();
        int safeTimeout = (int) Math.clamp(timeoutSeconds == null ? DEFAULT_OTP_TIMEOUT_SECONDS : timeoutSeconds, 2, 30);
        boolean safeMobileEnabled = enabled && mobileLoginEnabled;

        upsert(KEY_OTP_ENABLED, String.valueOf(enabled), actorUsername);
        upsert(KEY_OTP_MOBILE_LOGIN_ENABLED, String.valueOf(safeMobileEnabled), actorUsername);
        upsert(KEY_OTP_URL, cleanUrl, actorUsername);
        upsert(KEY_OTP_TIMEOUT_SECONDS, String.valueOf(safeTimeout), actorUsername);
        upsert(KEY_OTP_ALLOWED_HOSTS, cleanHosts, actorUsername);

        if (clearSecret) {
            upsert(KEY_OTP_SECRET, "", actorUsername);
        } else if (rawSecret != null && !rawSecret.isBlank()) {
            String encrypted = OtpCryptoUtil.encryptSecret(otpKey32(), rawSecret.trim());
            upsert(KEY_OTP_SECRET, encrypted, actorUsername);
        }
        log.info("Updated OTP webhook settings by {}: enabled={}, mobileLoginEnabled={}, timeoutSeconds={}",
                actorUsername, enabled, safeMobileEnabled, safeTimeout);
    }

    /** Returns true only when {@code app.public-chat.enabled=true} in server configuration. */
    public boolean isPublicChatFeatureAllowed() {
        return publicChatFeatureAllowed;
    }

    /** Reads global limits and master switch for isolated public (unauthenticated) chatbots. */
    @Transactional(readOnly = true)
    public PublicChatSettings getPublicChatSettings() {
        boolean enabled = publicChatFeatureAllowed
                && !"false".equalsIgnoreCase(rawSetting(KEY_PUBLIC_ENABLED, "true"));
        long sessionLimit = Math.max(0L, parseLongOrDefault(
                rawSetting(KEY_PUBLIC_SESSION_TOKENS, ""), DEFAULT_PUBLIC_SESSION_TOKENS));
        long globalDaily = Math.max(0L, parseLongOrDefault(
                rawSetting(KEY_PUBLIC_GLOBAL_DAILY_TOKENS, ""), DEFAULT_PUBLIC_GLOBAL_DAILY_TOKENS));
        long botDaily = Math.max(0L, parseLongOrDefault(
                rawSetting(KEY_PUBLIC_BOT_DAILY_TOKENS, ""), DEFAULT_PUBLIC_BOT_DAILY_TOKENS));
        int ipPerHour = (int) Math.clamp(parseLongOrDefault(
                rawSetting(KEY_PUBLIC_IP_RATE_PER_HOUR, ""), DEFAULT_PUBLIC_IP_RATE_PER_HOUR), 1, 10_000);
        int maxConcurrent = (int) Math.clamp(parseLongOrDefault(
                rawSetting(KEY_PUBLIC_MAX_CONCURRENT, ""), DEFAULT_PUBLIC_MAX_CONCURRENT), 1, 64);
        int maxChars = (int) Math.clamp(parseLongOrDefault(
                rawSetting(KEY_PUBLIC_MAX_MESSAGE_CHARS, ""), DEFAULT_PUBLIC_MAX_MESSAGE_CHARS), 100, 20_000);
        int maxOutput = (int) Math.clamp(parseLongOrDefault(
                rawSetting(KEY_PUBLIC_MAX_OUTPUT_TOKENS, ""), DEFAULT_PUBLIC_MAX_OUTPUT_TOKENS), 64, 16_384);
        int maxTurns = (int) Math.clamp(parseLongOrDefault(
                rawSetting(KEY_PUBLIC_MAX_HISTORY_TURNS, ""), DEFAULT_PUBLIC_MAX_HISTORY_TURNS), 0, 30);
        return new PublicChatSettings(enabled, sessionLimit, globalDaily, botDaily,
                ipPerHour, maxConcurrent, maxChars, maxOutput, maxTurns);
    }

    /** Updates global public chatbot policies from {@code /admin/settings}. */
    @Transactional
    public void updatePublicChatSettings(boolean enabled,
                                         Long sessionTokenLimit,
                                         Long globalDailyTokenLimit,
                                         Long defaultBotDailyTokenLimit,
                                         Integer ipRequestsPerHour,
                                         Integer maxConcurrentRequests,
                                         Integer maxMessageChars,
                                         Integer maxOutputTokens,
                                         Integer maxHistoryTurns,
                                         String actorUsername) {
        if (!publicChatFeatureAllowed) {
            throw new IllegalStateException("قابلیت چت‌بات عمومی در تنظیمات سرور (app.public-chat.enabled) غیرفعال است");
        }
        long safeSession = sessionTokenLimit == null ? DEFAULT_PUBLIC_SESSION_TOKENS : Math.max(0L, sessionTokenLimit);
        long safeGlobalDaily = globalDailyTokenLimit == null ? DEFAULT_PUBLIC_GLOBAL_DAILY_TOKENS : Math.max(0L, globalDailyTokenLimit);
        long safeBotDaily = defaultBotDailyTokenLimit == null ? DEFAULT_PUBLIC_BOT_DAILY_TOKENS : Math.max(0L, defaultBotDailyTokenLimit);
        int safeIp = (int) Math.clamp(ipRequestsPerHour == null ? DEFAULT_PUBLIC_IP_RATE_PER_HOUR : ipRequestsPerHour, 1, 10_000);
        int safeConcurrent = (int) Math.clamp(maxConcurrentRequests == null ? DEFAULT_PUBLIC_MAX_CONCURRENT : maxConcurrentRequests, 1, 64);
        int safeChars = (int) Math.clamp(maxMessageChars == null ? DEFAULT_PUBLIC_MAX_MESSAGE_CHARS : maxMessageChars, 100, 20_000);
        int safeOutput = (int) Math.clamp(maxOutputTokens == null ? DEFAULT_PUBLIC_MAX_OUTPUT_TOKENS : maxOutputTokens, 64, 16_384);
        int safeTurns = (int) Math.clamp(maxHistoryTurns == null ? DEFAULT_PUBLIC_MAX_HISTORY_TURNS : maxHistoryTurns, 0, 30);

        upsert(KEY_PUBLIC_ENABLED, String.valueOf(enabled), actorUsername);
        upsert(KEY_PUBLIC_SESSION_TOKENS, String.valueOf(safeSession), actorUsername);
        upsert(KEY_PUBLIC_GLOBAL_DAILY_TOKENS, String.valueOf(safeGlobalDaily), actorUsername);
        upsert(KEY_PUBLIC_BOT_DAILY_TOKENS, String.valueOf(safeBotDaily), actorUsername);
        upsert(KEY_PUBLIC_IP_RATE_PER_HOUR, String.valueOf(safeIp), actorUsername);
        upsert(KEY_PUBLIC_MAX_CONCURRENT, String.valueOf(safeConcurrent), actorUsername);
        upsert(KEY_PUBLIC_MAX_MESSAGE_CHARS, String.valueOf(safeChars), actorUsername);
        upsert(KEY_PUBLIC_MAX_OUTPUT_TOKENS, String.valueOf(safeOutput), actorUsername);
        upsert(KEY_PUBLIC_MAX_HISTORY_TURNS, String.valueOf(safeTurns), actorUsername);

        log.info("Updated public chatbot settings by {}: enabled={}, sessionTokens={}, globalDaily={}, botDaily={}, ipPerHour={}, maxConcurrent={}",
                actorUsername, enabled, safeSession, safeGlobalDaily, safeBotDaily, safeIp, safeConcurrent);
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
                writePrivately(keyPath, Base64.getEncoder().encodeToString(generated));
                cachedOtpKey32 = generated;
            } catch (Exception ex) {
                throw new IllegalStateException(
                        "Unable to load or persist OTP encryption key under " + keyPath
                                + ". Configure APP_OTP_ENCRYPTION_KEY or ensure data-dir is writable (A08).", ex);
            }
            return cachedOtpKey32;
        }
    }

    /** Only the account of this application may read the key. Windows inherits the permissions of the data folder. */
    private static void writePrivately(Path file, String text) throws IOException {
        if (file.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            Files.createFile(file, java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                    java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")));
        }
        Files.writeString(file, text);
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
