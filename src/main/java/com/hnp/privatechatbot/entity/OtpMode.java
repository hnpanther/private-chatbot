package com.hnp.privatechatbot.entity;

/**
 * Per-user One-Time Password (OTP) sign-in policy.
 *
 * <ul>
 *   <li>{@link #NONE} — Standard password sign-in only (unless an assigned role requires a second step)</li>
 *   <li>{@link #SECOND_STEP} — Password (Local or Active Directory) followed by a 6-digit OTP code</li>
 *   <li>{@link #ONLY} — Mobile-phone OTP sign-in without a password (not permitted for AD-only accounts)</li>
 * </ul>
 */
public enum OtpMode {
    NONE,
    SECOND_STEP,
    ONLY
}
