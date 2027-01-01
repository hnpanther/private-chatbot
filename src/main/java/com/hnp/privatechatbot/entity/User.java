package com.hnp.privatechatbot.entity;

import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.ToString;

import java.time.LocalDateTime;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.Set;

/**
 * Application user — local database or Active Directory authenticated alike.
 *
 * <p>A user may belong to multiple roles and departments. Department membership controls
 * which chatbots the user can access; {@code ROLE_ADMIN} users bypass department checks.
 *
 * <p>{@code loginType} restricts which authentication mechanism may sign this user in:
 * <ul>
 *   <li>{@code 0} ({@link #LOGIN_TYPE_ANY}) — either local password or Active Directory</li>
 *   <li>{@code 1} ({@link #LOGIN_TYPE_LOCAL_ONLY}) — local database password only</li>
 *   <li>{@code 2} ({@link #LOGIN_TYPE_AD_ONLY}) — Active Directory only</li>
 * </ul>
 */
@Entity
@Table(name = "users")
@Data
@NoArgsConstructor
public class User {

    /** Account may sign in via either Active Directory or local BCrypt password. */
    public static final int LOGIN_TYPE_ANY = 0;

    /** Account is restricted strictly to local database password authentication. */
    public static final int LOGIN_TYPE_LOCAL_ONLY = 1;

    /** Account is restricted strictly to Active Directory authentication. */
    public static final int LOGIN_TYPE_AD_ONLY = 2;

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(unique = true, nullable = false, length = 100)
    private String username;

    /** BCrypt-encoded password hash. Never printed by {@code toString()}. */
    @ToString.Exclude
    @Column(nullable = false)
    private String password;

    @Column(name = "full_name", nullable = false, length = 200)
    private String fullName;

    @Column(length = 200)
    private String email;

    /** Normalized mobile phone number used for OTP webhook delivery (e.g., {@code 09123456789}). */
    @Column(length = 20)
    private String mobile;

    /**
     * Restricts which authentication provider may accept this account:
     * 0 = either, 1 = local database only, 2 = Active Directory only.
     */
    @Column(name = "login_type", nullable = false, columnDefinition = "integer default 0")
    private int loginType = LOGIN_TYPE_ANY;

    /** Per-user OTP mode: {@code NONE}, {@code SECOND_STEP}, or {@code ONLY}. */
    @Enumerated(EnumType.STRING)
    @Column(name = "otp_mode", nullable = false, length = 20, columnDefinition = "varchar(20) default 'NONE'")
    private OtpMode otpMode = OtpMode.NONE;

    @Column(nullable = false)
    private boolean enabled = true;

    /** Monotonic version bumped on password, loginType, otpMode, contact, or status changes to invalidate sessions/OTPs (A07). */
    @Column(name = "security_version", nullable = false, columnDefinition = "bigint default 0")
    private long securityVersion = 0L;

    /** Lowercased, trimmed username for database-enforced case-insensitive uniqueness (A26). */
    @Column(name = "canonical_username", unique = true, nullable = false, length = 100)
    private String canonicalUsername;

    /** Lowercased, trimmed email (null when blank) for database-enforced case-insensitive uniqueness (A26). */
    @Column(name = "canonical_email", unique = true, length = 200)
    private String canonicalEmail;

    @PrePersist
    @PreUpdate
    public void syncCanonicalIdentity() {
        if (username != null) {
            username = username.trim();
            canonicalUsername = username.toLowerCase(java.util.Locale.ROOT);
        }
        if (email != null) {
            String trimmed = email.trim();
            email = trimmed.isEmpty() ? null : trimmed;
            canonicalEmail = trimmed.isEmpty() ? null : trimmed.toLowerCase(java.util.Locale.ROOT);
        } else {
            canonicalEmail = null;
        }
    }

    /** Increments {@link #securityVersion} so existing sessions and pending OTP challenges are invalidated (A07). */
    public void bumpSecurityVersion() {
        this.securityVersion = this.securityVersion + 1L;
    }

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt = LocalDateTime.now();

    /**
     * Optional user-specific daily token cap:
     * null = follow assigned group / global limit, -1 = explicitly unlimited, > 0 = daily token limit.
     */
    @Column(name = "daily_token_limit")
    private Long dailyTokenLimit;

    /**
     * Optional user-specific 30-day monthly token cap:
     * null = follow assigned group / global limit, -1 = explicitly unlimited, > 0 = monthly token limit.
     */
    @Column(name = "monthly_token_limit")
    private Long monthlyTokenLimit;

    /**
     * Optional personal response style preference configured by the user (Phase 12).
     * Applied as a low-priority formatting preference; never overrides system prompts or guardrails.
     */
    @Column(name = "custom_instructions", length = 1000)
    private String customInstructions;

    /** Eagerly loaded so Spring Security has authority data without extra queries. */
    @ManyToMany(fetch = FetchType.EAGER)
    @JoinTable(
            name = "user_roles",
            joinColumns = @JoinColumn(name = "user_id"),
            inverseJoinColumns = @JoinColumn(name = "role_id")
    )
    private Set<Role> roles = new HashSet<>();

    /** Eagerly loaded to allow chatbot access checks on every request. */
    @ManyToMany(fetch = FetchType.EAGER)
    @JoinTable(
            name = "user_departments",
            joinColumns = @JoinColumn(name = "user_id"),
            inverseJoinColumns = @JoinColumn(name = "department_id")
    )
    private Set<Department> departments = new HashSet<>();

    /**
     * Resolves the effective OTP mode by combining the user's own setting with any group policy
     * that requires a second step ({@link Role#isRequireOtpSecondStep()}). The stricter rule wins.
     */
    @Transient
    public OtpMode getEffectiveOtpMode() {
        OtpMode own = otpMode != null ? otpMode : OtpMode.NONE;
        boolean groupRequiresSecondStep = roles != null
                && roles.stream().anyMatch(Role::isRequireOtpSecondStep);
        if (own == OtpMode.NONE && groupRequiresSecondStep) {
            return OtpMode.SECOND_STEP;
        }
        return own;
    }

    /** Returns true if the user holds the given Spring Security role name. */
    public boolean hasRole(String roleName) {
        return roles != null && roles.stream().anyMatch(r -> r.getName().equals(roleName));
    }

    /** Returns true if any of the user's assigned groups grants the specified {@link Permission}. */
    public boolean hasPermission(Permission permission) {
        if (permission == null || roles == null || roles.isEmpty()) {
            return false;
        }
        if (hasRole("ROLE_ADMIN")) {
            return true;
        }
        return roles.stream().anyMatch(r -> r.getEffectivePermissions().contains(permission));
    }

    /** Computes the union of effective permissions across all assigned groups. */
    @Transient
    public Set<Permission> getEffectivePermissions() {
        if (roles == null || roles.isEmpty()) {
            return EnumSet.noneOf(Permission.class);
        }
        if (hasRole("ROLE_ADMIN")) {
            return EnumSet.allOf(Permission.class);
        }
        Set<Permission> union = EnumSet.noneOf(Permission.class);
        for (Role r : roles) {
            union.addAll(r.getEffectivePermissions());
        }
        return union;
    }
}
