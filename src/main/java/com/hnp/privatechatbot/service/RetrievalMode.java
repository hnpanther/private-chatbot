package com.hnp.privatechatbot.service;

import java.util.Locale;

/**
 * Which sources a turn may read. Organizational search stays available unless the
 * user asks for attachments only, or the chatbot has retrieval switched off.
 */
public enum RetrievalMode {
    AUTO,
    ATTACHMENTS_ONLY,
    COMBINED;

    /** Blank means {@link #AUTO}. Any other unknown token is rejected. */
    public static RetrievalMode parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return AUTO;
        }
        try {
            return valueOf(raw.trim().toUpperCase(Locale.ROOT).replace('-', '_'));
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("حالت جستجو نامعتبر است");
        }
    }

    /**
     * Organizational retrieval for this turn.
     * Combined mode asks for both sides, so a chatbot with retrieval disabled is a conflict.
     */
    public boolean organizational(boolean ragEnabled) {
        if (this == ATTACHMENTS_ONLY) {
            return false;
        }
        if (this == COMBINED && !ragEnabled) {
            throw new IllegalArgumentException(
                    "جستجوی ترکیبی در این چت‌بات خاموش است چون بازیابی اسناد سازمان غیرفعال است");
        }
        return ragEnabled;
    }
}
