package com.hnp.privatechatbot.entity;

import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.EnumSet;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;

/**
 * Represents an access group / Spring Security role.
 *
 * <p>Supports three built-in fixed groups ({@link FixedRole#ROLE_ADMIN}, {@link FixedRole#ROLE_DEPT_ADMIN},
 * {@link FixedRole#ROLE_USER}) plus any number of administrator-defined or cloned custom groups
 * with customizable {@link Permission} sets and optional daily/monthly token limits.
 *
 * <p>Token quota semantics on {@link #dailyTokenLimit} and {@link #monthlyTokenLimit}:
 * <ul>
 *   <li>{@code null} — Inherit the system-wide global token limit from {@code AppSettingService}</li>
 *   <li>{@code -1} — Explicitly unlimited (exempt from global token limits)</li>
 *   <li>{@code > 0} — Maximum combined prompt + completion tokens allowed per user in this group</li>
 * </ul>
 */
@Entity
@Table(name = "roles")
@Data
@NoArgsConstructor
public class Role {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Spring Security authority identifier — always begins with {@code "ROLE_"}. */
    @Column(unique = true, nullable = false, length = 80)
    private String name;

    /** Human-readable Persian group title displayed in admin tables and user badges. */
    @Column(name = "display_name", length = 120)
    private String displayName;

    @Column(length = 300)
    private String description;

    /** True for the three built-in {@link FixedRole} groups whose core permissions cannot be deleted. */
    @Column(name = "system_role", nullable = false, columnDefinition = "boolean default false")
    private boolean systemRole = false;

    /** When true, every member of this group must complete an OTP second step on sign-in. */
    @Column(name = "require_otp_second_step", nullable = false, columnDefinition = "boolean default false")
    private boolean requireOtpSecondStep = false;

    /** Optional daily token cap per user in this group (null = global default, -1 = unlimited). */
    @Column(name = "daily_token_limit")
    private Long dailyTokenLimit;

    /** Optional 30-day rolling monthly token cap per user in this group (null = global default, -1 = unlimited). */
    @Column(name = "monthly_token_limit")
    private Long monthlyTokenLimit;

    /**
     * Per-member upload ceiling in bytes for private chat files.
     * {@code null} follows the application default, {@code -1} means the server hard ceiling,
     * and a positive value is this group's own cap.
     */
    @Column(name = "attachment_max_bytes")
    private Long attachmentMaxBytes;

    /**
     * Formats this group may attach. Empty means every supported format when
     * {@link Permission#CHAT_ATTACH_FILE} is granted. A user in several groups receives the union.
     */
    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(name = "role_attachment_formats", joinColumns = @JoinColumn(name = "role_id"))
    @Enumerated(EnumType.STRING)
    @Column(name = "format_name", length = 20)
    private Set<AttachmentFormat> attachmentFormats = new HashSet<>();

    /** Granular capabilities granted to members of this group. */
    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(name = "role_permissions", joinColumns = @JoinColumn(name = "role_id"))
    @Enumerated(EnumType.STRING)
    @Column(name = "permission", length = 60)
    private Set<Permission> permissions = new HashSet<>();

    public Role(String name, String description) {
        this.name = name;
        this.description = description;
        FixedRole.of(name).ifPresent(fixed -> {
            this.displayName = fixed.getDisplayNameFa();
            this.systemRole = true;
        });
    }

    /**
     * Returns the effective permission set for this group.
     * Built-in {@link FixedRole} records always resolve their canonical code-defined permissions.
     */
    @Transient
    public Set<Permission> getEffectivePermissions() {
        Optional<FixedRole> fixed = FixedRole.of(name);
        if (fixed.isPresent()) {
            return fixed.get().getPermissions();
        }
        if (permissions == null || permissions.isEmpty()) {
            return EnumSet.noneOf(Permission.class);
        }
        return EnumSet.copyOf(permissions);
    }

    /** Display label preferring {@link #displayName}, falling back to {@link #description} or {@link #name}. */
    @Transient
    public String getLabel() {
        if (displayName != null && !displayName.isBlank()) {
            return displayName;
        }
        if (description != null && !description.isBlank()) {
            return description;
        }
        return name;
    }
}
