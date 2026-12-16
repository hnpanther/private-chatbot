package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.service.tika.TikaReading;

/**
 * Turns an OCR reading of one private image into text the owner can inspect.
 * A blank region stays visible instead of being dropped.
 */
public final class ChatImageText {

    /** User-facing notice for a region the OCR lane returned empty. */
    public static final String UNREADABLE_REGION = "بخشی از تصویر خوانده نشد.";

    /** Stored when OCR is switched off, so the file is not left queued. */
    public static final String OCR_DISABLED = "خواندن تصویر در این سامانه خاموش است.";

    private ChatImageText() {
    }

    /**
     * One block per Tika unit, prefixed with its page number when the reader supplied one.
     * An empty reading becomes the unreadable-region notice.
     */
    public static String compose(TikaReading reading) {
        if (reading == null || reading.units() == null || reading.units().isEmpty()) {
            return UNREADABLE_REGION;
        }
        StringBuilder out = new StringBuilder();
        for (TikaReading.Unit unit : reading.units()) {
            String part = unit.layer();
            if ((part == null || part.isBlank()) && unit.ocr() != null) {
                part = unit.ocr();
            }
            boolean blank = part == null || part.isBlank();
            if (!out.isEmpty()) {
                out.append('\n');
            }
            if (unit.number() > 0) {
                out.append("صفحه ").append(unit.number()).append(": ");
            }
            out.append(blank ? UNREADABLE_REGION : part.strip());
        }
        String text = out.toString().strip();
        return text.isEmpty() ? UNREADABLE_REGION : text;
    }
}
