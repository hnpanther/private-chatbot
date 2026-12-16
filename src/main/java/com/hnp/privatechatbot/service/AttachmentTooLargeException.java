package com.hnp.privatechatbot.service;

/**
 * The attachment text does not fit this turn intact.
 * Callers retrieve a private corpus instead of cutting the text or sending it anyway.
 */
public class AttachmentTooLargeException extends IllegalArgumentException {

    public AttachmentTooLargeException(int actual, int room) {
        super("متن پیوست‌ها در این نوبت جا نمی‌شود (" + actual
                + " نویسه در برابر ظرفیت " + room
                + "). متن بریده نمی‌شود تا پاسخ از روی متن ناقص ساخته نشود.");
    }
}
