package com.hnp.privatechatbot.util;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;

/**
 * Cryptographic and normalization helpers for Phase 14 OTP sign-in:
 * mobile normalization, 6-digit code formatting, masked destinations,
 * AES-256-GCM secret encryption at rest, and HMAC-SHA256 signing/hashing.
 */
public final class OtpCryptoUtil {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String AES_PREFIX = "enc:v1:";
    private static final int GCM_IV_BYTES = 12;
    private static final int GCM_TAG_BITS = 128;
    /** Strict 11-digit Iranian mobile format starting with {@code 09} (e.g., {@code 09112347633}). */
    private static final java.util.regex.Pattern MOBILE_PATTERN = java.util.regex.Pattern.compile("^09\\d{9}$");
    /** Strict email format disallowing leading/trailing/consecutive dots and malformed domain labels. */
    private static final java.util.regex.Pattern EMAIL_PATTERN = java.util.regex.Pattern.compile(
            "^[a-z0-9](?:[a-z0-9._%+-]{0,62}[a-z0-9])?@(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,63}$");

    private OtpCryptoUtil() {
    }

    /** Generates a cryptographically strong 6-digit decimal OTP code ({@code 000000}..{@code 999999}). */
    public static String generateSixDigitCode() {
        return String.format("%06d", RANDOM.nextInt(1_000_000));
    }

    /**
     * Normalizes an Iranian mobile number (converting Persian/Arabic digits, stripping separators, and converting
     * {@code +989...}/{@code 00989...}/{@code 989...}/{@code 9...} prefixes to {@code 09XXXXXXXXX}) and strictly
     * validates the 11-digit {@code 09XXXXXXXXX} format (e.g., {@code 09112347633}).
     *
     * @return normalized 11-digit mobile number, or {@code null} if {@code raw} is blank
     * @throws IllegalArgumentException if non-blank input is not a valid 11-digit {@code 09...} mobile number
     */
    public static String normalizeMobile(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String ascii = foldDigits(raw.trim());
        StringBuilder digits = new StringBuilder(ascii.length());
        for (int i = 0; i < ascii.length(); i++) {
            char c = ascii.charAt(i);
            if (c >= '0' && c <= '9') {
                digits.append(c);
            } else if (c == '+' || c == '-' || c == ' ' || c == '(' || c == ')' || c == '\u200C') {
                // Ignored formatting characters.
            } else {
                throw new IllegalArgumentException("شماره تلفن همراه باید ۱۱ رقم باشد و با 09 شروع شود (مثلاً 09112347633)");
            }
        }
        String d = digits.toString();
        if (d.startsWith("0098") && d.length() == 14 && d.charAt(4) == '9') {
            d = "0" + d.substring(4);
        } else if (d.startsWith("98") && d.length() == 12 && d.charAt(2) == '9') {
            d = "0" + d.substring(2);
        } else if (d.length() == 10 && d.charAt(0) == '9') {
            d = "0" + d;
        }
        if (!MOBILE_PATTERN.matcher(d).matches()) {
            throw new IllegalArgumentException("شماره تلفن همراه باید ۱۱ رقم باشد و با 09 شروع شود (مثلاً 09112347633)");
        }
        return d;
    }

    /**
     * Trims, lowercases, and strictly validates an email address (max 150 chars, no consecutive dots, valid domain).
     *
     * @return normalized lowercase email, or {@code null} if {@code raw} is blank
     * @throws IllegalArgumentException if non-blank input is not a valid email address
     */
    public static String normalizeEmail(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String clean = raw.trim().toLowerCase(java.util.Locale.ROOT);
        if (clean.length() > 150 || clean.contains("..") || !EMAIL_PATTERN.matcher(clean).matches()) {
            throw new IllegalArgumentException("فرمت ایمیل وارد شده معتبر نیست (مثلاً name@company.local): " + raw.trim());
        }
        return clean;
    }

    /** Normalizes a submitted OTP code by folding Persian/Arabic digits and stripping spaces. */
    public static String normalizeOtpCode(String raw) {
        if (raw == null) {
            return "";
        }
        return foldDigits(raw).replaceAll("[\\s-]+", "");
    }

    /** Converts Persian ({@code U+06F0..U+06F9}) and Arabic-Indic ({@code U+0660..U+0669}) digits to ASCII. */
    public static String foldDigits(String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(input.length());
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (c >= '\u06F0' && c <= '\u06F9') {
                sb.append((char) ('0' + (c - '\u06F0')));
            } else if (c >= '\u0660' && c <= '\u0669') {
                sb.append((char) ('0' + (c - '\u0660')));
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /** Masks a mobile number for UI display (e.g., {@code 0912***6789}). */
    public static String maskMobile(String mobile) {
        if (mobile == null || mobile.length() < 7) {
            return "***";
        }
        return mobile.substring(0, 4) + "***" + mobile.substring(mobile.length() - 4);
    }

    /** Masks an email address for UI display (e.g., {@code a***@company.local}). */
    public static String maskEmail(String email) {
        if (email == null || !email.contains("@")) {
            return "***";
        }
        int at = email.indexOf('@');
        if (at <= 1) {
            return "***" + email.substring(at);
        }
        return email.charAt(0) + "***" + email.substring(at);
    }

    /** Computes lowercase hex HMAC-SHA256 of {@code message} with {@code key}. */
    public static String hmacSha256Hex(byte[] key, String message) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            byte[] digest = mac.doFinal(message.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HMAC-SHA256 is unavailable", ex);
        }
    }

    /** Constant-time string comparison resistant to timing side-channels. */
    public static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    /** Encrypts a secret string with AES-256-GCM using the given 32-byte key. */
    public static String encryptSecret(byte[] key32, String plaintext) {
        if (plaintext == null || plaintext.isEmpty()) {
            return "";
        }
        try {
            byte[] iv = new byte[GCM_IV_BYTES];
            RANDOM.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key32, "AES"), new GCMParameterSpec(GCM_TAG_BITS, iv));
            byte[] ciphertext = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            byte[] combined = new byte[iv.length + ciphertext.length];
            System.arraycopy(iv, 0, combined, 0, iv.length);
            System.arraycopy(ciphertext, 0, combined, iv.length, ciphertext.length);
            return AES_PREFIX + Base64.getEncoder().encodeToString(combined);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Failed encrypting OTP webhook secret", ex);
        }
    }

    /** Decrypts an AES-256-GCM secret stored with {@link #encryptSecret(byte[], String)}. */
    public static String decryptSecret(byte[] key32, String stored) {
        if (stored == null || stored.isBlank()) {
            return "";
        }
        if (!stored.startsWith(AES_PREFIX)) {
            return stored;
        }
        try {
            byte[] combined = Base64.getDecoder().decode(stored.substring(AES_PREFIX.length()));
            if (combined.length <= GCM_IV_BYTES) {
                throw new IllegalStateException("Corrupted encrypted secret");
            }
            byte[] iv = new byte[GCM_IV_BYTES];
            byte[] ciphertext = new byte[combined.length - GCM_IV_BYTES];
            System.arraycopy(combined, 0, iv, 0, GCM_IV_BYTES);
            System.arraycopy(combined, GCM_IV_BYTES, ciphertext, 0, ciphertext.length);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key32, "AES"), new GCMParameterSpec(GCM_TAG_BITS, iv));
            return new String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException ex) {
            throw new IllegalStateException("Failed decrypting OTP webhook secret", ex);
        }
    }

    /** Derives a deterministic 32-byte key via SHA-256 from an arbitrary seed string. */
    public static byte[] deriveKey32(String seed) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(seed.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("SHA-256 is unavailable", ex);
        }
    }
}
