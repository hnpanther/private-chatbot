package com.hnp.privatechatbot.entity;

/**
 * Fine-grained functional capabilities assigned to {@link Role} groups.
 *
 * <p>A user's effective permissions are the union of permissions across all roles/groups
 * assigned to them. Each permission also projects as a Spring Security authority prefixed
 * with {@code PERM_} (e.g., {@code PERM_CHAT_VIEW_CITATIONS}).
 */
public enum Permission {

    // ── Chat Workspace Capabilities ──────────────────────────────────────────
    CHAT_USE(
            "گفتگوی پایه با چت‌بات",
            "ارسال پیام و گفتگو با چت‌بات‌های مجاز در محدوده واحد سازمانی",
            "محیط گفتگو"
    ),
    CHAT_VIEW_CITATIONS(
            "مشاهده منابع بازیابی‌شده (RAG)",
            "نمایش مستندات مرجع و پیش‌نمایش متن قطعات بازیابی‌شده در زیر پیام‌های چت",
            "محیط گفتگو"
    ),
    CHAT_THINKING_TOGGLE(
            "انتخاب حالت استدلال عمیق",
            "امکان روشن یا خاموش کردن استدلال عمیق (Thinking) مدل در صفحه چت",
            "محیط گفتگو"
    ),
    CHAT_ADVANCED_TOOLS(
            "ابزارهای پیشرفته مکالمه",
            "امکان سنجاق کردن، تغییر عنوان، خروجی Markdown، چاپ و بازتولید پاسخ",
            "محیط گفتگو"
    ),

    // ── Department-Scoped Management Capabilities ────────────────────────────
    DEPT_MANAGE_CHATBOTS(
            "مدیریت چت‌بات‌های واحد",
            "تعریف و ویرایش چت‌بات‌های مربوط به واحد سازمانی خود و زیرمجموعه‌ها",
            "مدیریت واحد"
    ),
    DEPT_MANAGE_DOCUMENTS(
            "مدیریت اسناد پایگاه دانش واحد",
            "بارگذاری فایل و اختصاص اسناد RAG به چت‌بات‌های واحد سازمانی خود",
            "مدیریت واحد"
    ),

    // ── System-Wide Administration & Audit Capabilities ──────────────────────
    ADMIN_ALL_DEPARTMENTS(
            "دسترسی سراسری به همه واحدها",
            "مشاهده و دسترسی بدون محدودیت واحد به تمام چت‌بات‌ها و اسناد سازمان",
            "مدیریت کلان"
    ),
    ADMIN_MANAGE_USERS(
            "مدیریت کاربران و گروه‌های دسترسی",
            "ایجاد و ویرایش کاربران، گروه‌ها/نقش‌ها و سهمیه اختصاصی توکن",
            "مدیریت کلان"
    ),
    ADMIN_MANAGE_DEPARTMENTS(
            "مدیریت ساختار واحدهای سازمانی",
            "تعریف و ویرایش درخت سلسله‌مراتبی واحدها و زیرمجموعه‌ها",
            "مدیریت کلان"
    ),
    ADMIN_MANAGE_API_KEYS(
            "مدیریت کلیدهای API خارجی",
            "ایجاد و ابطال API Key جهت تزریق فایل و بردارهای آماده به pgVector",
            "مدیریت کلان"
    ),
    ADMIN_MANAGE_SETTINGS(
            "تنظیمات سراسری و محدودیت توکن",
            "تنظیم سقف مصرف توکن پیش‌فرض سامانه و تنظیمات عمومی",
            "مدیریت کلان"
    ),
    ADMIN_AUDIT_CHATS(
            "نظارت و بازبینی مکالمات کاربران",
            "مشاهده و کنترل جلسات چت و پیام‌های مبادله‌شده در سامانه",
            "مدیریت کلان"
    );

    private final String titleFa;
    private final String descriptionFa;
    private final String categoryFa;

    Permission(String titleFa, String descriptionFa, String categoryFa) {
        this.titleFa = titleFa;
        this.descriptionFa = descriptionFa;
        this.categoryFa = categoryFa;
    }

    public String getTitleFa() {
        return titleFa;
    }

    public String getDescriptionFa() {
        return descriptionFa;
    }

    public String getCategoryFa() {
        return categoryFa;
    }

    /** Spring Security authority name (e.g., {@code PERM_CHAT_VIEW_CITATIONS}). */
    public String authority() {
        return "PERM_" + name();
    }
}
