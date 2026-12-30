package com.hnp.privatechatbot.entity;

import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * Machine-to-machine API credential used by external services (e.g., OCR / ETL pipelines)
 * to ingest files and pre-computed vector embeddings into {@code pgVector} via {@code /api/v1/external/**}.
 *
 * <p>Modeled after {@code file-management}'s {@code ApiKey} security design:
 * <ul>
 *   <li>Presented once at creation as {@code pck_<24-char-hex-keyId>_<base64url-256bit-secret>}.</li>
 *   <li>Only {@link #keyId} (public indexed lookup prefix) and {@link #secretHash} (hex SHA-256 of the secret)
 *       are persisted; the plaintext secret is never stored and cannot be recovered after creation.</li>
 *   <li>Supports reversible enable/disable ({@link #enabled}), optional expiry ({@link #expiresAt}),
 *       and irreversible permanent revocation ({@link #revokedAt}).</li>
 * </ul>
 */
@Entity
@Table(name = "api_keys")
@Data
@NoArgsConstructor
public class ApiKey {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Public 24-character hex identifier enabling single-row indexed lookup before hash verification. */
    @Column(name = "key_id", unique = true, nullable = false, length = 32, updatable = false)
    private String keyId;

    /** Hex-encoded SHA-256 hash of the 256-bit secret portion. */
    @Column(name = "secret_hash", nullable = false, length = 64, updatable = false)
    private String secretHash;

    @Column(name = "title", nullable = false, length = 120)
    private String title;

    @Column(name = "description", length = 500)
    private String description;

    @Column(name = "enabled", nullable = false)
    private boolean enabled = true;

    /** Optional expiration timestamp; null means the key does not expire. */
    @Column(name = "expires_at")
    private LocalDateTime expiresAt;

    /** Irreversible revocation timestamp; once set, the key is permanently burned. */
    @Column(name = "revoked_at")
    private LocalDateTime revokedAt;

    /** Stamped periodically (every 5 minutes) when external requests authenticate with this key. */
    @Column(name = "last_used_at")
    private LocalDateTime lastUsedAt;

    @Column(name = "created_by", length = 100)
    private String createdBy;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt = LocalDateTime.now();

    /**
     * Comma-separated capability scopes granted to this key: {@code INGEST}, {@code READ}, {@code DELETE}, {@code ADMIN} (A09).
     * Defaults to least-privilege {@code INGEST,READ} so integration errors cannot delete unrelated documents.
     */
    @Column(name = "scopes", nullable = false, length = 255)
    private String scopes = "INGEST,READ";

    /** Optional comma-separated list of chatbot IDs this key may ingest into or read; null/blank permits all bots. */
    @Column(name = "allowed_chatbot_ids", length = 1000)
    private String allowedChatbotIds;

    /** Returns true when this API key holds {@code scope} (or {@code ADMIN}). */
    @Transient
    public boolean hasScope(String scope) {
        if (scope == null || scopes == null || scopes.isBlank()) return false;
        String wanted = scope.trim().toUpperCase(java.util.Locale.ROOT);
        for (String token : scopes.split(",")) {
            String t = token.trim().toUpperCase(java.util.Locale.ROOT);
            if (t.equals("ADMIN") || t.equals(wanted)) return true;
        }
        return false;
    }

    /** Returns the explicitly allowed chatbot IDs, or empty set when unrestricted. */
    @Transient
    public java.util.Set<Long> allowedChatBotIdSet() {
        if (allowedChatbotIds == null || allowedChatbotIds.isBlank()) return java.util.Set.of();
        java.util.Set<Long> out = new java.util.LinkedHashSet<>();
        for (String token : allowedChatbotIds.split(",")) {
            String t = token.trim();
            if (!t.isEmpty()) {
                try {
                    out.add(Long.parseLong(t));
                } catch (NumberFormatException ignored) {
                    // Ignore malformed tokens
                }
            }
        }
        return out;
    }

    /** Returns true if this credential is currently active, unrevoked, and unexpired. */
    @Transient
    public boolean isUsableAt(LocalDateTime now) {
        return enabled
                && revokedAt == null
                && (expiresAt == null || expiresAt.isAfter(now));
    }

    @Transient
    public boolean isExpiredAt(LocalDateTime now) {
        return revokedAt == null && expiresAt != null && !expiresAt.isAfter(now);
    }
}
