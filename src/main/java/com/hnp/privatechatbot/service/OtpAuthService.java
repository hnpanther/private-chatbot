package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.entity.OtpChallenge;
import com.hnp.privatechatbot.entity.OtpMode;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.repository.OtpChallengeRepository;
import com.hnp.privatechatbot.repository.UserRepository;
import com.hnp.privatechatbot.security.LoginAttempts;
import com.hnp.privatechatbot.util.OtpCryptoUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;

/**
 * Coordinates durable one-time password (OTP) challenges for both:
 * <ul>
 *   <li><b>Second-step OTP ({@code SECOND_STEP}):</b> issued immediately after password (Local or AD)
 *       authentication succeeds, before granting any Spring Security authorities.</li>
 *   <li><b>Mobile-only OTP ({@code ONLY}):</b> passwordless sign-in initiated by normalized mobile
 *       number (disallowed for Active Directory-only accounts).</li>
 * </ul>
 *
 * <p>All codes are 6-digit {@link java.security.SecureRandom} values stored solely as keyed
 * HMAC-SHA256 digests with 2-minute expiry, 5-attempt ceiling, 60-second resend cooldown, and
 * per-account / per-IP request rate limiting.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class OtpAuthService {

    public static final int CODE_TTL_SECONDS = 120;
    public static final int RESEND_COOLDOWN_SECONDS = 60;
    public static final int MAX_ATTEMPTS = 5;
    public static final int MAX_REQUESTS_PER_USER_WINDOW = 6;
    public static final int MAX_REQUESTS_PER_IP_WINDOW = 15;
    public static final int RATE_WINDOW_MINUTES = 15;

    private final OtpChallengeRepository challengeRepository;
    private final UserRepository userRepository;
    private final AppSettingService appSettingService;
    private final OtpWebhookClient webhookClient;
    private final LoginAttempts loginAttempts;

    /** Sliding window timestamps per client IP to prevent SMS flooding. */
    private final Map<String, ConcurrentLinkedDeque<Long>> ipRequests = new ConcurrentHashMap<>();

    /** Result of initiating an OTP challenge. */
    public record StartResult(boolean started, String challengeId, String maskedDestination,
                              String errorCode, String errorMessageFa) {
        public static StartResult ok(String challengeId, String maskedDestination) {
            return new StartResult(true, challengeId, maskedDestination, null, null);
        }
        public static StartResult fail(String code, String messageFa) {
            return new StartResult(false, null, null, code, messageFa);
        }
    }

    /** Result of verifying a submitted 6-digit OTP code. */
    public record VerifyResult(boolean verified, User user, boolean locked, String errorMessageFa) {
        public static VerifyResult ok(User user) {
            return new VerifyResult(true, user, false, null);
        }
        public static VerifyResult fail(boolean locked, String messageFa) {
            return new VerifyResult(false, null, locked, messageFa);
        }
    }

    /** Returns true when OTP webhook delivery is enabled and has a non-blank target URL. */
    @Transactional(readOnly = true)
    public boolean isOtpEnabled() {
        AppSettingService.OtpWebhookSettings cfg = appSettingService.getOtpWebhookSettings();
        return cfg.enabled() && cfg.url() != null && !cfg.url().isBlank();
    }

    /** Returns true only when both OTP webhook delivery AND passwordless mobile-phone login are enabled. */
    @Transactional(readOnly = true)
    public boolean isMobileLoginEnabled() {
        AppSettingService.OtpWebhookSettings cfg = appSettingService.getOtpWebhookSettings();
        return cfg.enabled() && cfg.mobileLoginEnabled() && cfg.url() != null && !cfg.url().isBlank();
    }

    /**
     * Issues a second-step OTP challenge after password authentication succeeded.
     * Refuses sign-in if the webhook is disabled, unreachable, or the user has no delivery contact.
     */
    @Transactional
    public StartResult startSecondStep(User user, String sessionId, String remoteIp) {
        if (user == null || !user.isEnabled()) {
            return StartResult.fail("disabled", "حساب کاربری غیرفعال است.");
        }
        AppSettingService.OtpWebhookSettings cfg = appSettingService.getOtpWebhookSettings();
        if (!cfg.enabled() || cfg.url().isBlank()) {
            log.warn("OTP second-step refused: webhook is not configured for user={}", user.getUsername());
            return StartResult.fail("unavailable", "سرویس ارسال کد یک‌بارمصرف در دسترس نیست. با مدیر سامانه تماس بگیرید.");
        }
        String mobile = user.getMobile();
        if (mobile == null || mobile.isBlank()) {
            log.warn("OTP second-step refused: no mobile registered on user={}", user.getUsername());
            return StartResult.fail("no_contact", "شماره تلفن همراه برای ارسال کد یک‌بارمصرف ثبت نشده است.");
        }
        if (!allowIpRequest(remoteIp) || !allowUserRequest(user.getId())) {
            return StartResult.fail("rate_limited", "تعداد درخواست‌های کد یک‌بارمصرف بیش از حد مجاز است. دقایقی دیگر تلاش کنید.");
        }
        String masked = OtpCryptoUtil.maskMobile(mobile);
        return issueAndDispatch(user, sessionId, OtpChallenge.PURPOSE_SECOND_STEP, masked, cfg);
    }

    /**
     * Handles a passwordless mobile-phone sign-in request ({@code OtpMode.ONLY}).
     * Always returns a non-disclosing state to avoid enumerating registered mobile numbers.
     */
    @Transactional
    public StartResult requestMobileOnlyLogin(String rawMobile, String sessionId, String remoteIp) {
        AppSettingService.OtpWebhookSettings cfg = appSettingService.getOtpWebhookSettings();
        if (!cfg.enabled() || !cfg.mobileLoginEnabled() || cfg.url().isBlank()) {
            return StartResult.fail("mobile_disabled", "ورود مستقیم با شماره تلفن همراه توسط مدیر سامانه غیرفعال شده است.");
        }
        if (!allowIpRequest(remoteIp)) {
            return StartResult.fail("rate_limited", "تعداد درخواست‌ها بیش از حد مجاز است. دقایقی دیگر تلاش کنید.");
        }
        String normalized;
        try {
            normalized = OtpCryptoUtil.normalizeMobile(rawMobile);
        } catch (IllegalArgumentException ex) {
            return StartResult.ok(null, null);
        }
        if (normalized == null) {
            return StartResult.ok(null, null);
        }

        List<User> matches = userRepository.findByMobile(normalized);
        if (matches.size() != 1) {
            if (matches.size() > 1) {
                log.warn("Mobile-only OTP refused due to ambiguous mobile match count={}", matches.size());
            }
            return StartResult.ok(null, null);
        }
        User user = matches.getFirst();
        if (!user.isEnabled()
                || user.getLoginType() == User.LOGIN_TYPE_AD_ONLY
                || user.getEffectiveOtpMode() != OtpMode.ONLY
                || loginAttempts.isLocked(user.getUsername())) {
            return StartResult.ok(null, null);
        }
        if (!allowUserRequest(user.getId()) || isInResendCooldown(user.getId())) {
            return StartResult.ok(null, null);
        }
        StartResult issued = issueAndDispatch(user, sessionId, OtpChallenge.PURPOSE_MOBILE_ONLY, null, cfg);
        if (!issued.started()) {
            // Do not leak whether the number existed on webhook error during mobile-only flow,
            // except when the webhook itself is completely unreachable.
            return StartResult.fail("unavailable", "سرویس ارسال کد یک‌بارمصرف در دسترس نیست. کمی بعد دوباره تلاش کنید.");
        }
        return issued;
    }

    /**
     * Resends a fresh 6-digit code for an existing session-bound challenge after enforcing the 60s cooldown.
     */
    @Transactional
    public StartResult resend(String challengeId, String sessionId, String remoteIp) {
        if (challengeId == null || challengeId.isBlank() || sessionId == null) {
            return StartResult.fail("missing", "نشست تایید کد معتبر نیست. لطفاً دوباره وارد شوید.");
        }
        OtpChallenge current = challengeRepository.findById(challengeId).orElse(null);
        if (current == null || !sessionId.equals(current.getSessionId())) {
            return StartResult.fail("missing", "نشست تایید کد معتبر نیست. لطفاً دوباره وارد شوید.");
        }
        User user = current.getUser();
        if (user == null || !user.isEnabled() || loginAttempts.isLocked(user.getUsername())) {
            return StartResult.fail("locked", "امکان ارسال مجدد کد وجود ندارد.");
        }
        if (isInResendCooldown(user.getId())) {
            return StartResult.fail("cooldown", "لطفاً حداقل ۶۰ ثانیه پیش از درخواست مجدد کد صبر کنید.");
        }
        if (!allowIpRequest(remoteIp) || !allowUserRequest(user.getId())) {
            return StartResult.fail("rate_limited", "تعداد درخواست‌ها بیش از حد مجاز است. دقایقی دیگر تلاش کنید.");
        }
        AppSettingService.OtpWebhookSettings cfg = appSettingService.getOtpWebhookSettings();
        if (!cfg.enabled() || cfg.url().isBlank()) {
            return StartResult.fail("unavailable", "سرویس ارسال کد یک‌بارمصرف در دسترس نیست.");
        }
        if (OtpChallenge.PURPOSE_MOBILE_ONLY.equals(current.getPurpose()) && !cfg.mobileLoginEnabled()) {
            current.setCancelled(true);
            challengeRepository.save(current);
            return StartResult.fail("mobile_disabled", "ورود مستقیم با شماره تلفن همراه غیرفعال شده است.");
        }
        return issueAndDispatch(user, sessionId, current.getPurpose(), current.getMaskedDestination(), cfg);
    }

    /**
     * Verifies a submitted 6-digit code against the session-bound durable challenge.
     * Wrong codes increment the attempt counter and count toward {@link LoginAttempts} lockout.
     */
    @Transactional
    public VerifyResult verify(String challengeId, String sessionId, String rawCode, String remoteIp) {
        String code = OtpCryptoUtil.normalizeOtpCode(rawCode);
        if (code.length() != 6 || !code.chars().allMatch(Character::isDigit)) {
            return VerifyResult.fail(false, "کد تایید باید ۶ رقم باشد.");
        }
        if (challengeId == null || challengeId.isBlank() || sessionId == null) {
            return VerifyResult.fail(false, "کد تایید نامعتبر یا منقضی شده است.");
        }
        OtpChallenge challenge = challengeRepository.findById(challengeId).orElse(null);
        if (challenge == null || !sessionId.equals(challenge.getSessionId())) {
            return VerifyResult.fail(false, "کد تایید نامعتبر یا منقضی شده است.");
        }
        // Re-check policy at verification time so turning off mobile login immediately invalidates in-flight codes.
        if (OtpChallenge.PURPOSE_MOBILE_ONLY.equals(challenge.getPurpose()) && !isMobileLoginEnabled()) {
            challenge.setCancelled(true);
            challengeRepository.save(challenge);
            return VerifyResult.fail(false, "ورود مستقیم با شماره تلفن همراه توسط مدیر سامانه غیرفعال شده است.");
        }
        User user = userRepository.findById(challenge.getUser().getId()).orElse(null);
        if (user == null || !user.isEnabled()) {
            challenge.setCancelled(true);
            challengeRepository.save(challenge);
            return VerifyResult.fail(false, "حساب کاربری غیرفعال است.");
        }
        if (loginAttempts.isLocked(user.getUsername())) {
            loginAttempts.refused(user.getUsername(), remoteIp);
            return VerifyResult.fail(true, "تلاش‌های ناموفق بیش از حد مجاز بوده است. لطفاً چند دقیقه دیگر دوباره تلاش کنید.");
        }

        LocalDateTime now = LocalDateTime.now();
        if (!challenge.isActiveAt(now)) {
            return VerifyResult.fail(false, "کد تایید منقضی شده یا قبلاً استفاده شده است. لطفاً دوباره وارد شوید.");
        }

        String expectedHash = hashChallengeCode(challenge.getId(), code);
        if (!OtpCryptoUtil.constantTimeEquals(challenge.getCodeHash(), expectedHash)) {
            challenge.setAttempts(challenge.getAttempts() + 1);
            if (challenge.getAttempts() >= challenge.getMaxAttempts()) {
                challenge.setCancelled(true);
            }
            challengeRepository.save(challenge);
            loginAttempts.failed(user.getUsername(), remoteIp);
            boolean nowLocked = loginAttempts.isLocked(user.getUsername());
            log.info("OTP verification failed: user={}, attempts={}/{}, locked={}",
                    user.getUsername(), challenge.getAttempts(), challenge.getMaxAttempts(), nowLocked);
            return VerifyResult.fail(nowLocked, nowLocked
                    ? "تلاش‌های ناموفق بیش از حد مجاز بوده است. لطفاً چند دقیقه دیگر دوباره تلاش کنید."
                    : "کد تایید اشتباه است.");
        }

        challenge.setConsumedAt(now);
        challengeRepository.save(challenge);
        loginAttempts.succeeded(user.getUsername());
        log.info("OTP verification succeeded: user={}, purpose={}", user.getUsername(), challenge.getPurpose());
        return VerifyResult.ok(user);
    }

    /** Cancels all active OTP challenges for a user (called when mobile/email changes). */
    @Transactional
    public void cancelActiveForUser(Long userId) {
        if (userId != null) {
            challengeRepository.cancelActiveByUserId(userId);
        }
    }

    /** Sends a safe administrative test request to verify webhook connectivity and HMAC signing. */
    public OtpWebhookClient.DeliveryResult sendAdminTest(String testMobile) {
        AppSettingService.OtpWebhookSettings cfg = appSettingService.getOtpWebhookSettings();
        if (cfg.url() == null || cfg.url().isBlank()) {
            throw new IllegalArgumentException("ابتدا آدرس وب‌هوک OTP را ذخیره کنید.");
        }
        String normalizedMobile = testMobile != null && !testMobile.isBlank()
                ? OtpCryptoUtil.normalizeMobile(testMobile)
                : "09000000000";
        OtpWebhookClient.Payload payload = new OtpWebhookClient.Payload(
                UUID.randomUUID().toString(),
                "000000",
                normalizedMobile,
                null,
                CODE_TTL_SECONDS,
                "TEST"
        );
        return webhookClient.send(cfg, payload);
    }

    private StartResult issueAndDispatch(User user, String sessionId, String purpose,
                                         String maskedDestination, AppSettingService.OtpWebhookSettings cfg) {
        challengeRepository.cancelActiveByUserId(user.getId());
        String requestId = UUID.randomUUID().toString();
        String code = OtpCryptoUtil.generateSixDigitCode();
        LocalDateTime now = LocalDateTime.now();

        OtpChallenge challenge = new OtpChallenge();
        challenge.setId(requestId);
        challenge.setUser(user);
        challenge.setSessionId(sessionId);
        challenge.setPurpose(purpose);
        challenge.setCodeHash(hashChallengeCode(requestId, code));
        challenge.setMaskedDestination(maskedDestination);
        challenge.setAttempts(0);
        challenge.setMaxAttempts(MAX_ATTEMPTS);
        challenge.setCreatedAt(now);
        challenge.setExpiresAt(now.plusSeconds(CODE_TTL_SECONDS));
        challengeRepository.save(challenge);

        OtpWebhookClient.Payload payload = new OtpWebhookClient.Payload(
                requestId,
                code,
                user.getMobile(),
                OtpChallenge.PURPOSE_SECOND_STEP.equals(purpose) ? user.getEmail() : null,
                CODE_TTL_SECONDS,
                purpose
        );
        OtpWebhookClient.DeliveryResult result = webhookClient.send(cfg, payload);
        if (!result.accepted()) {
            challenge.setCancelled(true);
            challengeRepository.save(challenge);
            return StartResult.fail("unavailable", "ارسال کد یک‌بارمصرف با خطا مواجه شد. لطفاً با مدیر سامانه تماس بگیرید.");
        }
        return StartResult.ok(requestId, maskedDestination);
    }

    private String hashChallengeCode(String challengeId, String code) {
        return OtpCryptoUtil.hmacSha256Hex(appSettingService.otpHashKey(), challengeId + ":" + code);
    }

    private boolean isInResendCooldown(Long userId) {
        return challengeRepository.findTopByUserIdOrderByCreatedAtDesc(userId)
                .map(last -> Duration.between(last.getCreatedAt(), LocalDateTime.now()).getSeconds() < RESEND_COOLDOWN_SECONDS)
                .orElse(false);
    }

    private boolean allowUserRequest(Long userId) {
        LocalDateTime since = LocalDateTime.now().minusMinutes(RATE_WINDOW_MINUTES);
        return challengeRepository.countByUserIdAndCreatedAtAfter(userId, since) < MAX_REQUESTS_PER_USER_WINDOW;
    }

    private boolean allowIpRequest(String remoteIp) {
        String key = (remoteIp == null || remoteIp.isBlank()) ? "unknown" : remoteIp.trim();
        long now = System.currentTimeMillis();
        long cutoff = now - Duration.ofMinutes(RATE_WINDOW_MINUTES).toMillis();
        ConcurrentLinkedDeque<Long> queue = ipRequests.computeIfAbsent(key, k -> new ConcurrentLinkedDeque<>());
        synchronized (queue) {
            while (!queue.isEmpty() && queue.peekFirst() < cutoff) {
                queue.pollFirst();
            }
            if (queue.size() >= MAX_REQUESTS_PER_IP_WINDOW) {
                return false;
            }
            queue.addLast(now);
            return true;
        }
    }
}
