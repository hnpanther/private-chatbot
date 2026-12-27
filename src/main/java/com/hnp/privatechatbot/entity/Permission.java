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
    CHAT_FEEDBACK(
            "ثبت بازخورد برای پاسخ‌ها",
            "دکمه‌های «مفید بود» و «مفید نبود» زیر پاسخ دستیار",
            "محیط گفتگو"
    ),
    CHAT_VIEW_CITATIONS(
            "مشاهده منبع پاسخ (سند و گزارش)",
            "نمایش نام سند یا گزارشی که پاسخ از آن آمده، همراه با پیش‌نمایش متن. بدون این دسترسی، پاسخ هم نام منبع را نمی‌آورد",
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
    CHAT_COPY_REPLY(
            "کپی متن پاسخ",
            "دکمهٔ کپی متن کامل پاسخ دستیار",
            "محیط گفتگو"
    ),
    CHAT_COPY_CODE(
            "کپی کد",
            "دکمهٔ کپی بلوک کد، کد Mermaid و متن جدول",
            "محیط گفتگو"
    ),
    CHAT_DOWNLOAD_VISUAL(
            "دانلود نمودار و جدول",
            "ذخیرهٔ تصویر نمودار، تصویر دیاگرام و فایل CSV جدول",
            "محیط گفتگو"
    ),
    CHAT_ATTACH_FILE(
            "ارسال فایل در گفتگو",
            "پیوست کردن فایل خصوصی به مکالمه، در محدودهٔ فرمت و حجم همین گروه",
            "محیط گفتگو"
    ),
    CHAT_DOWNLOAD_ATTACHMENT(
            "دانلود فایل پیوست",
            "دریافت فایل خصوصی که خود کاربر در گفتگو بارگذاری کرده است",
            "محیط گفتگو"
    ),

    // ── Image and scan capabilities. Each box is independent of document upload. ──
    CHAT_ATTACH_IMAGE(
            "ارسال تصویر در گفتگو",
            "پیوست کردن PNG و JPEG خصوصی، جدا از مجوز ارسال سند",
            "تصویر و اسکن"
    ),
    CHAT_VIEW_IMAGE_THUMBNAIL(
            "دیدن تصویر کوچک",
            "نمایش تصویر کوچک محلی کنار نام فایل، بدون دریافت اصل فایل",
            "تصویر و اسکن"
    ),
    CHAT_DOWNLOAD_IMAGE(
            "دانلود اصل تصویر",
            "دریافت فایل اصلی PNG یا JPEG که خود کاربر بارگذاری کرده است",
            "تصویر و اسکن"
    ),
    CHAT_VIEW_OCR_TEXT(
            "دیدن متن استخراج‌شده از تصویر",
            "مشاهدهٔ متن OCR و بخش‌هایی که خوانده نشده‌اند",
            "تصویر و اسکن"
    ),
    CHAT_USE_IMAGE_OCR(
            "استفاده از متن OCR در پاسخ",
            "فرستادن متن استخراج‌شده از تصویر به مدل به‌عنوان شاهد",
            "تصویر و اسکن"
    ),
    CHAT_USE_IMAGE_VISION(
            "تفسیر بصری تصویر",
            "فرستادن خود تصویر فقط به مدلی که پشتیبانی تصویر آن اعلام شده است",
            "تصویر و اسکن"
    ),

    // ── User Ticketing & Support ──────────────────────────────────────────────
    TICKET_USE(
            "ثبت و پیگیری تیکت پشتیبانی",
            "ارسال تیکت پشتیبانی برای مدیر چت‌بات یا مدیر سامانه و پیگیری پاسخ‌ها",
            "پشتیبانی و تیکت"
    ),

    // ── Department-Scoped Management Capabilities ────────────────────────────
    DEPT_MANAGE_CHATBOTS(
            "فعال‌سازی چت‌بات‌های واحد",
            "فعال یا غیرفعال کردن چت‌بات‌های واحد سازمانی خود و زیرمجموعه‌ها",
            "مدیریت واحد"
    ),
    DEPT_MANAGE_DOCUMENTS(
            "مدیریت اسناد پایگاه دانش واحد",
            "بارگذاری، حذف تکی یا گروهی و اختصاص اسناد RAG به چت‌بات‌های واحد سازمانی خود",
            "مدیریت واحد"
    ),
    DEPT_MANAGE_ACCESS(
            "مدیریت اعضای چت‌بات‌های واحد",
            "تأیید/رد درخواست عضویت، فعال یا غیرفعال کردن دسترسی کاربران به چت‌بات‌های واحد و تعیین محدودهٔ اسناد",
            "مدیریت واحد"
    ),
    DEPT_MANAGE_TICKETS(
            "بررسی تیکت‌های چت‌بات‌های واحد",
            "مشاهده، پاسخ‌گویی و تغییر وضعیت تیکت‌های مربوط به چت‌بات‌های واحد سازمانی خود",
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
    ADMIN_IMPORT_USERS(
            "ورود گروهی کاربران با اکسل",
            "بارگذاری فایل اکسل برای ایجاد گروهی کاربران همراه با واحد سازمانی و گروه دسترسی",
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
    ),
    ADMIN_MANAGE_ATTACHMENTS(
            "مدیریت پیوست‌های گفتگو",
            "مشاهده و حذف تکی یا گروهی فایل‌های خصوصی همهٔ کاربران و تعیین مدت نگهداری آن‌ها",
            "مدیریت کلان"
    ),
    ADMIN_REVIEW_FEEDBACK(
            "بررسی بازخورد کاربران",
            "مشاهدهٔ سؤال، پاسخ و منابع پاسخ‌هایی که کاربران ارزیابی کرده‌اند و ثبت نتیجهٔ بررسی",
            "مدیریت کلان"
    ),
    ADMIN_MANAGE_ACCESS(
            "مدیریت سراسری درخواست‌ها و اعضای چت‌بات",
            "بررسی تمام درخواست‌های عضویت، فعال/غیرفعال‌سازی دسترسی کاربران و تعیین محدودهٔ اسناد برای افراد و گروه‌ها",
            "مدیریت کلان"
    ),
    ADMIN_MANAGE_CATEGORIES(
            "مدیریت دسته‌بندی اسناد",
            "ایجاد، ویرایش و حذف دسته‌بندی‌های اسناد پایگاه دانش برای کنترل دسترسی گروهی و فردی",
            "مدیریت کلان"
    ),
    ADMIN_MANAGE_TICKETS(
            "مدیریت سراسری تیکت‌های پشتیبانی",
            "مشاهده، پاسخ‌گویی و مدیریت تمام تیکت‌های ثبت‌شده در سامانه",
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
