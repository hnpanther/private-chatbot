package com.hnp.privatechatbot.util;

import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

/**
 * Converts Gregorian dates and timestamps into the Solar Hijri (Shamsi / Jalali) calendar
 * formatted with Persian digits.
 *
 * <p>Registered as {@code @Component("shamsi")} so Thymeleaf views invoke it via
 * {@code ${@shamsi.format(date)}} and {@code ${@shamsi.formatTime(date)}}.
 */
@Component("shamsi")
public class ShamsiDateUtil {

    private static final int[] G_DAYS_IN_MONTH = {31, 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31};
    private static final int[] J_DAYS_IN_MONTH = {31, 31, 31, 31, 31, 31, 30, 30, 30, 30, 30, 29};

    /** Formats a {@link LocalDateTime} as {@code YYYY/MM/DD - HH:mm} in Persian digits. */
    public String format(LocalDateTime dt) {
        if (dt == null) {
            return "";
        }
        int[] j = toJalali(dt.getYear(), dt.getMonthValue(), dt.getDayOfMonth());
        String s = String.format("%04d/%02d/%02d - %02d:%02d",
                j[0], j[1], j[2], dt.getHour(), dt.getMinute());
        return toPersianDigits(s);
    }

    /** Formats only the time portion ({@code HH:mm}) in Persian digits. */
    public String formatTime(LocalDateTime dt) {
        if (dt == null) {
            return "";
        }
        return toPersianDigits(String.format("%02d:%02d", dt.getHour(), dt.getMinute()));
    }

    /**
     * Canonical FarsiWeb Gregorian-to-Jalali calendar conversion algorithm.
     *
     * @param gy Gregorian year (e.g. 2026)
     * @param gm Gregorian month (1..12)
     * @param gd Gregorian day of month (1..31)
     * @return {@code [jalaliYear, jalaliMonth, jalaliDay]}
     */
    public static int[] toJalali(int gy, int gm, int gd) {
        int gyOffset = gy - 1600;
        int gmOffset = gm - 1;
        int gdOffset = gd - 1;

        int gDayNo = 365 * gyOffset
                + (gyOffset + 3) / 4
                - (gyOffset + 99) / 100
                + (gyOffset + 399) / 400;

        for (int i = 0; i < gmOffset; ++i) {
            gDayNo += G_DAYS_IN_MONTH[i];
        }
        if (gmOffset > 1 && ((gy % 4 == 0 && gy % 100 != 0) || (gy % 400 == 0))) {
            gDayNo++;
        }
        gDayNo += gdOffset;

        int jDayNo = gDayNo - 79;
        int jNp = jDayNo / 12053;
        jDayNo %= 12053;

        int jy = 979 + 33 * jNp + 4 * (jDayNo / 1461);
        jDayNo %= 1461;

        if (jDayNo >= 366) {
            jy += (jDayNo - 1) / 365;
            jDayNo = (jDayNo - 1) % 365;
        }

        int jm = 0;
        while (jm < 11 && jDayNo >= J_DAYS_IN_MONTH[jm]) {
            jDayNo -= J_DAYS_IN_MONTH[jm];
            jm++;
        }
        int jd = jDayNo + 1;

        return new int[]{jy, jm + 1, jd};
    }

    private String toPersianDigits(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (char c : s.toCharArray()) {
            sb.append(c >= '0' && c <= '9' ? (char) ('۰' + (c - '0')) : c);
        }
        return sb.toString();
    }
}
