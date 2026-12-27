package com.hnp.privatechatbot.dto;

import com.hnp.privatechatbot.entity.OtpMode;
import com.hnp.privatechatbot.entity.User;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;
import lombok.ToString;

import java.util.Set;

/**
 * Form DTO for creating or updating a user from the admin panel.
 *
 * <p>Password rules:
 * <ul>
 *   <li>On creation of a local/any user ({@code loginType} 0 or 1): required, 8 characters to 72 bytes.</li>
 *   <li>On creation of an Active Directory-only user ({@code loginType} 2): optional (if left blank,
 *       a random unguessable BCrypt hash is stored so the database column remains non-null).</li>
 *   <li>On update: blank means "retain current stored password".</li>
 * </ul>
 */
@Data
public class UserCreateRequest {

    @NotBlank
    @Size(min = 3, max = 100)
    private String username;

    /** Plain-text password — BCrypt-encoded before persistence and excluded from {@code toString()}. */
    @ToString.Exclude
    private String password;

    @NotBlank
    @Size(max = 200)
    private String fullName;

    @Size(max = 200)
    private String email;

    /** Optional normalized mobile number for OTP delivery. */
    private String mobile;

    /**
     * Allowed authentication backend:
     * 0 = either local or Active Directory (default), 1 = local only, 2 = Active Directory only.
     */
    private Integer loginType = User.LOGIN_TYPE_ANY;

    /** Optional per-user OTP mode ({@code NONE}, {@code SECOND_STEP}, or {@code ONLY}). */
    private OtpMode otpMode = OtpMode.NONE;

    /** IDs of {@link com.hnp.privatechatbot.entity.Role} records to assign. */
    private Set<Long> roleIds;

    /** IDs of {@link com.hnp.privatechatbot.entity.Department} records to assign. */
    private Set<Long> departmentIds;

    /** Optional user-level daily token limit (null = inherit group/global, -1 = unlimited, > 0 = limit). */
    private Long dailyTokenLimit;

    /** Optional user-level 30-day monthly token limit (null = inherit group/global, -1 = unlimited, > 0 = limit). */
    private Long monthlyTokenLimit;

    /**
     * Enforces password presence and minimum length during user creation ({@code @Valid}).
     * Active Directory-only accounts ({@code loginType == 2}) or mobile-OTP-only accounts
     * ({@code otpMode == ONLY}) may omit a local password.
     */
    @AssertTrue(message = "Password must be at least 8 characters for local authentication")
    public boolean isPasswordValidForLoginType() {
        int type = loginType != null ? loginType : User.LOGIN_TYPE_ANY;
        if ((type == User.LOGIN_TYPE_AD_ONLY || otpMode == OtpMode.ONLY)
                && (password == null || password.isBlank())) {
            return true;
        }
        return password != null && password.trim().length() >= com.hnp.privatechatbot.service.UserService.MIN_PASSWORD_LENGTH;
    }

    /** Prevents assigning passwordless OTP-only mode to an Active Directory-only account. */
    @AssertTrue(message = "OTP-only mode is not allowed for Active Directory-only accounts")
    public boolean isOtpModeCompatibleWithLoginType() {
        int type = loginType != null ? loginType : User.LOGIN_TYPE_ANY;
        return !(type == User.LOGIN_TYPE_AD_ONLY && otpMode == OtpMode.ONLY);
    }

    /** Requires a mobile phone number whenever any OTP mode is enabled. */
    @AssertTrue(message = "Mobile number is required when OTP is enabled")
    public boolean isMobilePresentWhenOtpEnabled() {
        if (otpMode == null || otpMode == OtpMode.NONE) {
            return true;
        }
        return mobile != null && !mobile.isBlank();
    }

    /** Validates that {@code loginType} is one of the three supported values (0, 1, or 2). */
    @AssertTrue(message = "Invalid loginType value")
    public boolean isLoginTypeSupported() {
        int type = loginType != null ? loginType : User.LOGIN_TYPE_ANY;
        return type == User.LOGIN_TYPE_ANY
                || type == User.LOGIN_TYPE_LOCAL_ONLY
                || type == User.LOGIN_TYPE_AD_ONLY;
    }
}
