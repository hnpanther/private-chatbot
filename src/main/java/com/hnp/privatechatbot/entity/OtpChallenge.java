package com.hnp.privatechatbot.entity;

import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.ToString;

import java.time.LocalDateTime;

/**
 * Durable one-time verification code challenge stored in PostgreSQL/H2 so verification works
 * consistently across application instances.
 *
 * <p>Only a keyed HMAC-SHA256 hash of the 6-digit code is stored — never the plaintext code.
 */
@Entity
@Table(name = "otp_challenges")
@Data
@NoArgsConstructor
public class OtpChallenge {

    /** Second step after verifying local or Active Directory password. */
    public static final String PURPOSE_SECOND_STEP = "SECOND_STEP";

    /** Passwordless sign-in initiated via the user's registered mobile number. */
    public static final String PURPOSE_MOBILE_ONLY = "MOBILE_ONLY";

    @Id
    @Column(length = 36)
    private String id;

    @ManyToOne(fetch = FetchType.EAGER, optional = false)
    @JoinColumn(name = "user_id", nullable = false)
    private User user;

    /** Browser HTTP session ID bound to this challenge. */
    @Column(name = "session_id", nullable = false, length = 128)
    private String sessionId;

    /** {@link #PURPOSE_SECOND_STEP} or {@link #PURPOSE_MOBILE_ONLY}. */
    @Column(nullable = false, length = 20)
    private String purpose;

    /** Keyed HMAC-SHA256 digest of {@code id + ":" + code}; excluded from {@code toString()}. */
    @ToString.Exclude
    @Column(name = "code_hash", nullable = false, length = 128)
    private String codeHash;

    /** Masked contact displayed on the OTP screen after password verification (never full mobile). */
    @Column(name = "masked_destination", length = 64)
    private String maskedDestination;

    @Column(nullable = false)
    private int attempts = 0;

    @Column(name = "max_attempts", nullable = false)
    private int maxAttempts = 5;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    @Column(name = "expires_at", nullable = false)
    private LocalDateTime expiresAt;

    @Column(name = "consumed_at")
    private LocalDateTime consumedAt;

    @Column(nullable = false)
    private boolean cancelled = false;

    /** Account {@link User#getSecurityVersion()} captured at challenge issue time to reject stale challenges (A07). */
    @Column(name = "security_version", nullable = false, columnDefinition = "bigint default 0")
    private long securityVersion = 0L;

    /** Returns true if this challenge can still be verified at {@code now}. */
    @Transient
    public boolean isActiveAt(LocalDateTime now) {
        return !cancelled && consumedAt == null && attempts < maxAttempts && expiresAt.isAfter(now);
    }
}
