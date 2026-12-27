package com.hnp.privatechatbot.entity;

import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * Defines the three immutable built-in groups/roles seeded on every installation,
 * following the {@code FixedRole} pattern from {@code file-management}:
 *
 * <ol>
 *   <li><b>{@link #ROLE_ADMIN}</b> — Full unrestricted system administrator: accesses all departments,
 *       sees RAG citations, controls deep reasoning, manages users/groups/departments/chatbots/documents/API keys/settings,
 *       and audits conversations.</li>
 *   <li><b>{@link #ROLE_DEPT_ADMIN}</b> — Department manager: accesses chatbots strictly within their
 *       assigned department hierarchy, sees RAG source citations beneath chat messages, can select
 *       deep reasoning ({@code Thinking}) mode, and manages chatbots/documents of their department.</li>
 *   <li><b>{@link #ROLE_USER}</b> — Regular user: chat and reply feedback only (within their
 *       assigned department hierarchy), without RAG source disclosures, deep-reasoning toggles, or admin tools.</li>
 * </ol>
 *
 * <p>Custom groups can be created from scratch or cloned from any of these three built-in templates.
 */
public enum FixedRole {

    ROLE_ADMIN(
            "مدیر کل سامانه",
            "دسترسی کامل به تمام بخش‌ها، واحدها، تنظیمات، کلیدهای API و نظارت بر مکالمات",
            Collections.unmodifiableSet(EnumSet.allOf(Permission.class))
    ),

    ROLE_DEPT_ADMIN(
            "مدیر واحد سازمانی",
            "دسترسی به چت‌بات‌های واحد خود و زیرمجموعه‌ها، مشاهده منابع RAG زیر پیام‌ها و انتخاب استدلال عمیق",
            Collections.unmodifiableSet(EnumSet.of(
                    Permission.CHAT_USE,
                    Permission.CHAT_FEEDBACK,
                    Permission.CHAT_VIEW_CITATIONS,
                    Permission.CHAT_THINKING_TOGGLE,
                    Permission.CHAT_ADVANCED_TOOLS,
                    Permission.CHAT_COPY_REPLY,
                    Permission.CHAT_COPY_CODE,
                    Permission.CHAT_DOWNLOAD_VISUAL,
                    Permission.CHAT_ATTACH_FILE,
                    Permission.CHAT_DOWNLOAD_ATTACHMENT,
                    Permission.CHAT_ATTACH_IMAGE,
                    Permission.CHAT_VIEW_IMAGE_THUMBNAIL,
                    Permission.CHAT_DOWNLOAD_IMAGE,
                    Permission.CHAT_VIEW_OCR_TEXT,
                    Permission.CHAT_USE_IMAGE_OCR,
                    Permission.CHAT_USE_IMAGE_VISION,
                    Permission.TICKET_USE,
                    Permission.DEPT_MANAGE_CHATBOTS,
                    Permission.DEPT_MANAGE_DOCUMENTS,
                    Permission.DEPT_MANAGE_ACCESS,
                    Permission.DEPT_MANAGE_TICKETS
            ))
    ),

    ROLE_USER(
            "کاربر عادی",
            "گفتگو با چت‌بات‌های مجاز واحد، ثبت بازخورد و ارسال تیکت پشتیبانی، بدون نمایش منابع داخلی یا تنظیمات مدل",
            Collections.unmodifiableSet(EnumSet.of(
                    Permission.CHAT_USE,
                    Permission.CHAT_FEEDBACK,
                    Permission.TICKET_USE
            ))
    );

    private final String displayNameFa;
    private final String descriptionFa;
    private final Set<Permission> permissions;

    FixedRole(String displayNameFa, String descriptionFa, Set<Permission> permissions) {
        this.displayNameFa = displayNameFa;
        this.descriptionFa = descriptionFa;
        this.permissions = permissions;
    }

    public String getDisplayNameFa() {
        return displayNameFa;
    }

    public String getDescriptionFa() {
        return descriptionFa;
    }

    public Set<Permission> getPermissions() {
        return permissions;
    }

    /** Resolves a built-in fixed role by its authority name (e.g. {@code "ROLE_ADMIN"}). */
    public static Optional<FixedRole> of(String roleName) {
        if (roleName == null || roleName.isBlank()) {
            return Optional.empty();
        }
        String normalized = roleName.trim().toUpperCase(Locale.ROOT);
        return Arrays.stream(values())
                .filter(fr -> fr.name().equals(normalized))
                .findFirst();
    }

    public static boolean isFixed(String roleName) {
        return of(roleName).isPresent();
    }
}
