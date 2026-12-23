package com.hnp.privatechatbot.util;

import org.springframework.stereotype.Component;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Locale;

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

    /** Formats a date as {@code 1405/07/01} with Latin digits, for tables, filters and prompts. */
    public static String plainDate(LocalDate date) {
        int[] j = toJalali(date.getYear(), date.getMonthValue(), date.getDayOfMonth());
        return String.format(Locale.ROOT, "%04d/%02d/%02d", j[0], j[1], j[2]);
    }

    /**
     * Converts a Shamsi date to the Gregorian calendar.
     *
     * @throws java.time.DateTimeException when the day does not exist, such as day 31 of Mehr
     */
    public static LocalDate toGregorian(int year, int month, int day) {
        if (year < 1200 || year > 1600 || month < 1 || month > 12 || day < 1 || day > 31) {
            throw new DateTimeException("Invalid Shamsi date");
        }
        // Start near the target and correct with the conversion above, so both directions always agree.
        int dayOfYear = (month <= 7 ? (month - 1) * 31 : 186 + (month - 7) * 30) + day - 1;
        LocalDate date = LocalDate.of(year + 621, 3, 20).plusDays(dayOfYear);
        for (int i = 0; i < 4; i++, date = date.plusDays(1)) {
            int[] j = toJalali(date.getYear(), date.getMonthValue(), date.getDayOfMonth());
            if (j[0] == year && j[1] == month && j[2] == day) return date;
        }
        throw new DateTimeException("Invalid Shamsi date");
    }

    private String toPersianDigits(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (char c : s.toCharArray()) {
            sb.append(c >= '0' && c <= '9' ? (char) ('۰' + (c - '0')) : c);
        }
        return sb.toString();
    }
}
