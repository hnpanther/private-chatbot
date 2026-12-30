package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.entity.ApiKey;
import com.hnp.privatechatbot.repository.ApiKeyRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

/**
 * Issues, authenticates, toggles, and revokes {@link ApiKey} credentials for the external
 * pgVector &amp; document ingestion REST API ({@code /api/v1/external/**}).
 *
 * <p>Credential format: {@code pck_<24-hex-keyId>_<base64url-256bit-secret>}.
 * Because {@code keyId} is pure lowercase hex, it never contains {@code '_'}, making token parsing
 * unambiguous even when the Base64URL secret contains underscores.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ApiKeyService {

    public static final String TOKEN_PREFIX = "pck_";
    private static final int KEY_ID_BYTES = 12;   // 96-bit public ID -> 24 hex chars
    private static final int SECRET_BYTES = 32;   // 256-bit cryptographic secret
    private static final long LAST_USED_STAMP_MINUTES = 5L;

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final Base64.Encoder BASE64_URL = Base64.getUrlEncoder().withoutPadding();

    /** One-time creation result carrying the full raw token (shown once to the administrator). */
    public record CreatedApiKey(Long id, String keyId, String title, String rawToken) {}

    private final ApiKeyRepository apiKeyRepository;

    @Transactional(readOnly = true)
    public List<ApiKey> findAll() {
        return apiKeyRepository.findAllByOrderByCreatedAtDesc();
    }

    /**
     * Generates a new API key, stores only its SHA-256 secret hash, and returns the raw credential once.
     */
    @Transactional
    public CreatedApiKey create(String title,
                                String description,
                                LocalDate expiresOn,
                                String creatorUsername) {
        return create(title, description, expiresOn, creatorUsername, "INGEST,READ,DELETE", null);
    }

    /**
     * Generates a new API key with explicit capability scopes ({@code INGEST}, {@code READ}, {@code DELETE}, {@code ADMIN})
     * and optional chatbot ID allowlist (A09).
     */
    @Transactional
    public CreatedApiKey create(String title,
                                String description,
                                LocalDate expiresOn,
                                String creatorUsername,
                                String scopes,
                                String allowedChatbotIds) {
        if (title == null || title.isBlank()) {
            throw new IllegalArgumentException("عنوان کلید API الزامی است");
        }
        if (expiresOn != null && !expiresOn.isAfter(LocalDate.now())) {
            throw new IllegalArgumentException("تاریخ انقضا باید در آینده باشد");
        }

        String keyId = HexFormat.of().formatHex(randomBytes(KEY_ID_BYTES));
        String secret = BASE64_URL.encodeToString(randomBytes(SECRET_BYTES));

        ApiKey entity = new ApiKey();
        entity.setKeyId(keyId);
        entity.setSecretHash(sha256Hex(secret));
        entity.setTitle(title.trim());
        entity.setDescription(description != null ? description.trim() : "");
        entity.setEnabled(true);
        entity.setExpiresAt(expiresOn != null ? expiresOn.plusDays(1).atStartOfDay() : null);
        entity.setCreatedBy(creatorUsername != null ? creatorUsername : "admin");
        entity.setCreatedAt(LocalDateTime.now());
        entity.setScopes(scopes != null && !scopes.isBlank() ? scopes.trim() : "INGEST,READ");
        entity.setAllowedChatbotIds(allowedChatbotIds != null && !allowedChatbotIds.isBlank() ? allowedChatbotIds.trim() : null);

        ApiKey saved = apiKeyRepository.save(entity);
        log.info("Issued new external API key: id={}, keyId={}, title='{}', scopes='{}', createdBy={}",
                saved.getId(), keyId, saved.getTitle(), saved.getScopes(), saved.getCreatedBy());

        return new CreatedApiKey(
                saved.getId(),
                keyId,
                saved.getTitle(),
                TOKEN_PREFIX + keyId + "_" + secret
        );
    }

    /**
     * Authenticates a presented {@code pck_...} credential in constant time.
     * Returns {@link Optional#empty()} uniformly for malformed, unknown, disabled, expired, or revoked keys.
     */
    @Transactional
    public Optional<ApiKey> authenticate(String presentedToken) {
        if (presentedToken == null) {
            return Optional.empty();
        }
        String trimmed = presentedToken.trim();
        if (!trimmed.startsWith(TOKEN_PREFIX)) {
            return Optional.empty();
        }
        String[] parts = trimmed.substring(TOKEN_PREFIX.length()).split("_", 2);
        if (parts.length != 2 || parts[0].isBlank() || parts[1].isBlank()) {
            return Optional.empty();
        }

        Optional<ApiKey> found = apiKeyRepository.findByKeyId(parts[0]);
        if (found.isEmpty()) {
            return Optional.empty();
        }

        ApiKey apiKey = found.get();
        byte[] expected = apiKey.getSecretHash().getBytes(StandardCharsets.UTF_8);
        byte[] actual = sha256Hex(parts[1]).getBytes(StandardCharsets.UTF_8);
        if (!MessageDigest.isEqual(expected, actual)) {
            return Optional.empty();
        }

        LocalDateTime now = LocalDateTime.now();
        if (!apiKey.isUsableAt(now)) {
            return Optional.empty();
        }

        if (apiKey.getLastUsedAt() == null
                || Duration.between(apiKey.getLastUsedAt(), now).toMinutes() >= LAST_USED_STAMP_MINUTES) {
            apiKey.setLastUsedAt(now);
            apiKeyRepository.save(apiKey);
        }
        return Optional.of(apiKey);
    }

    /** Reversibly enables or disables a non-revoked API key. */
    @Transactional
    public void toggleEnabled(Long id) {
        ApiKey key = apiKeyRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("کلید API یافت نشد: " + id));
        if (key.getRevokedAt() != null) {
            throw new IllegalStateException("کلید ابطال‌شده قابل فعال‌سازی مجدد نیست");
        }
        key.setEnabled(!key.isEnabled());
        apiKeyRepository.save(key);
        log.info("Toggled API key id={} ({}) -> enabled={}", id, key.getKeyId(), key.isEnabled());
    }

    /** Permanently revokes (burns) an API key so it can never authenticate again. */
    @Transactional
    public void revoke(Long id) {
        ApiKey key = apiKeyRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("کلید API یافت نشد: " + id));
        if (key.getRevokedAt() != null) {
            return;
        }
        key.setRevokedAt(LocalDateTime.now());
        key.setEnabled(false);
        apiKeyRepository.save(key);
        log.info("Permanently revoked API key id={} ({})", id, key.getKeyId());
    }

    private static byte[] randomBytes(int length) {
        byte[] buf = new byte[length];
        SECURE_RANDOM.nextBytes(buf);
        return buf;
    }

    private static String sha256Hex(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
