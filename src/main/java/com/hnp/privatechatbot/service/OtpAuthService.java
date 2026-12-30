package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.entity.OtpChallenge;
import com.hnp.privatechatbot.entity.OtpMode;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.repository.OtpChallengeRepository;
import com.hnp.privatechatbot.repository.UserRepository;
import com.hnp.privatechatbot.security.LoginAttempts;
import com.hnp.privatechatbot.util.OtpCryptoUtil;
import com.hnp.privatechatbot.util.SlidingWindow;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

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
    private final TransactionTemplate transaction;

    /** Requests per client IP to prevent SMS flooding. */
    private final SlidingWindow ipRequests = new SlidingWindow(Duration.ofMinutes(RATE_WINDOW_MINUTES), 50_000);

    /**
     * Mobile-only codes are issued and sent in the background, so the response takes the same time for a known and
     * an unknown number. The queue is limited, and a refused task is only logged.
     */
    private final ThreadPoolExecutor dispatcher = new ThreadPoolExecutor(4, 4, 1, TimeUnit.MINUTES,
            new ArrayBlockingQueue<>(200), Thread.ofPlatform().name("otp-dispatch-", 0).daemon().factory());

    /** The only answer to a failed mobile-only verification, whatever the reason was. */
    static final String MOBILE_CODE_REFUSED = "کد تایید نامعتبر یا منقضی شده است.";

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
     * No transaction is open while the webhook answers.
     */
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
        return issueAndDispatch(UUID.randomUUID().toString(), user, sessionId, OtpChallenge.PURPOSE_SECOND_STEP, masked, cfg);
    }

    /**
     * Handles a passwordless mobile-phone sign-in request ({@code OtpMode.ONLY}). The result never depends on the
     * number: every request receives a challenge id, and only the log says why no code was sent.
     */
    public StartResult requestMobileOnlyLogin(String rawMobile, String sessionId, String remoteIp) {
        AppSettingService.OtpWebhookSettings cfg = appSettingService.getOtpWebhookSettings();
        if (!cfg.enabled() || !cfg.mobileLoginEnabled() || cfg.url().isBlank()) {
            return StartResult.fail("mobile_disabled", "ورود مستقیم با شماره تلفن همراه توسط مدیر سامانه غیرفعال شده است.");
        }
        if (!allowIpRequest(remoteIp)) {
            return StartResult.fail("rate_limited", "تعداد درخواست‌ها بیش از حد مجاز است. دقایقی دیگر تلاش کنید.");
        }
        String requestId = UUID.randomUUID().toString();
        inBackground(() -> issueMobileCode(requestId, rawMobile, sessionId, cfg));
        return StartResult.ok(requestId, null);
    }

    private void issueMobileCode(String requestId, String rawMobile, String sessionId, AppSettingService.OtpWebhookSettings cfg) {
        String mobile;
        try {
            mobile = OtpCryptoUtil.normalizeMobile(rawMobile);
        } catch (IllegalArgumentException ex) {
            mobile = null;
        }
        List<User> matches = mobile == null ? List.of() : userRepository.findByMobile(mobile);
        if (matches.size() != 1) {
            log.info("Mobile sign-in code not sent: mobile={}, accounts={}", OtpCryptoUtil.maskMobile(mobile), matches.size());
            return;
        }
        User user = matches.getFirst();
        String refused = refusal(user, RESEND_COOLDOWN_SECONDS);
        if (refused != null) {
            log.info("Mobile sign-in code not sent: user={}, reason={}", user.getUsername(), refused);
            return;
        }
        issueAndDispatch(requestId, user, sessionId, OtpChallenge.PURPOSE_MOBILE_ONLY, null, cfg);
    }

    /** Why this account receives no mobile-only code now, or null. */
    private String refusal(User user, int cooldownSeconds) {
        if (!user.isEnabled()) return "disabled";
        if (user.getLoginType() == User.LOGIN_TYPE_AD_ONLY || user.getEffectiveOtpMode() != OtpMode.ONLY) return "sign-in method";
        if (loginAttempts.isLocked(user.getUsername())) return "locked";
        if (isInResendCooldown(user.getId(), cooldownSeconds)) return "cooldown";
        return allowUserRequest(user.getId()) ? null : "rate limit";
    }

    /**
     * Requests another mobile-only code. The caller enforces the waiting time by session, because it must also apply
     * to an unknown number. The answer is the same for every number.
     */
    public StartResult resendMobileOnly(String challengeId, String sessionId, String remoteIp) {
        AppSettingService.OtpWebhookSettings cfg = appSettingService.getOtpWebhookSettings();
        if (!cfg.enabled() || !cfg.mobileLoginEnabled() || cfg.url().isBlank()) {
            return StartResult.fail("mobile_disabled", "ورود مستقیم با شماره تلفن همراه غیرفعال شده است.");
        }
        if (!allowIpRequest(remoteIp)) {
            return StartResult.fail("rate_limited", "تعداد درخواست‌ها بیش از حد مجاز است. دقایقی دیگر تلاش کنید.");
        }
        String requestId = UUID.randomUUID().toString();
        inBackground(() -> {
            OtpChallenge current = challengeId == null ? null : challengeRepository.findById(challengeId).orElse(null);
            if (current == null || !sessionId.equals(current.getSessionId())
                    || !OtpChallenge.PURPOSE_MOBILE_ONLY.equals(current.getPurpose())) {
                log.info("Mobile sign-in code not sent again: no earlier code in this session");
                return;
            }
            // The first code was stored shortly after the session began to wait, so allow for that difference.
            User user = current.getUser();
            String refused = refusal(user, RESEND_COOLDOWN_SECONDS - 10);
            if (refused != null) {
                log.info("Mobile sign-in code not sent again: user={}, reason={}", user.getUsername(), refused);
                return;
            }
            issueAndDispatch(requestId, user, sessionId, OtpChallenge.PURPOSE_MOBILE_ONLY, null, cfg);
        });
        return StartResult.ok(requestId, null);
    }

    private void inBackground(Runnable task) {
        try {
            dispatcher.execute(() -> {
                try {
                    task.run();
                } catch (RuntimeException ex) {
                    log.error("Mobile sign-in code could not be issued", ex);
                }
            });
        } catch (RejectedExecutionException ex) {
            log.warn("Mobile sign-in code dropped: too many requests are waiting");
        }
    }

    /**
     * Resends a second-step code for an existing session-bound challenge after enforcing the 60s cooldown.
     * The password was already verified, so the exact reason may be shown.
     */
    public StartResult resend(String challengeId, String sessionId, String remoteIp) {
        if (challengeId == null || challengeId.isBlank() || sessionId == null) {
            return StartResult.fail("missing", "نشست تایید کد معتبر نیست. لطفاً دوباره وارد شوید.");
        }
        OtpChallenge current = challengeRepository.findById(challengeId).orElse(null);
        if (current == null || !sessionId.equals(current.getSessionId())
                || !OtpChallenge.PURPOSE_SECOND_STEP.equals(current.getPurpose())) {
            return StartResult.fail("missing", "نشست تایید کد معتبر نیست. لطفاً دوباره وارد شوید.");
        }
        User user = current.getUser() != null ? userRepository.findById(current.getUser().getId()).orElse(null) : null;
        if (user == null || !user.isEnabled() || loginAttempts.isLocked(user.getUsername())
                || current.getSecurityVersion() != user.getSecurityVersion()
                || user.getEffectiveOtpMode() != OtpMode.SECOND_STEP) {
            return StartResult.fail("locked", "امکان ارسال مجدد کد وجود ندارد.");
        }
        if (isInResendCooldown(user.getId(), RESEND_COOLDOWN_SECONDS)) {
            return StartResult.fail("cooldown", "لطفاً حداقل ۶۰ ثانیه پیش از درخواست مجدد کد صبر کنید.");
        }
        if (!allowIpRequest(remoteIp) || !allowUserRequest(user.getId())) {
            return StartResult.fail("rate_limited", "تعداد درخواست‌ها بیش از حد مجاز است. دقایقی دیگر تلاش کنید.");
        }
        AppSettingService.OtpWebhookSettings cfg = appSettingService.getOtpWebhookSettings();
        if (!cfg.enabled() || cfg.url().isBlank()) {
            return StartResult.fail("unavailable", "سرویس ارسال کد یک‌بارمصرف در دسترس نیست.");
        }
        return issueAndDispatch(UUID.randomUUID().toString(), user, sessionId, current.getPurpose(), current.getMaskedDestination(), cfg);
    }

    /**
     * Verifies a submitted 6-digit code against the session-bound durable challenge.
     * Wrong codes increment the attempt counter and count toward {@link LoginAttempts} lockout.
     *
     * @param mobileOnly the session started without a password, so a refusal must not say whether the number is known
     */
    @Transactional
    public VerifyResult verify(String challengeId, String sessionId, String rawCode, String remoteIp, boolean mobileOnly) {
        String code = OtpCryptoUtil.normalizeOtpCode(rawCode);
        if (code.length() != 6 || !code.chars().allMatch(Character::isDigit)) {
            return VerifyResult.fail(false, "کد تایید باید ۶ رقم باشد.");
        }
        VerifyResult result = check(challengeId, sessionId, code, remoteIp);
        if (mobileOnly && !result.verified()) {
            log.info("Mobile sign-in refused: locked={}, reason={}", result.locked(), result.errorMessageFa());
            return VerifyResult.fail(false, MOBILE_CODE_REFUSED);
        }
        return result;
    }

    private VerifyResult check(String challengeId, String sessionId, String code, String remoteIp) {
        if (challengeId == null || challengeId.isBlank() || sessionId == null) {
            return VerifyResult.fail(false, MOBILE_CODE_REFUSED);
        }
        OtpChallenge challenge = challengeRepository.findForCheck(challengeId).orElse(null);
        if (challenge == null || !sessionId.equals(challenge.getSessionId())) {
            return VerifyResult.fail(false, "کد تایید نامعتبر یا منقضی شده است.");
        }
        // Checked again here, so turning off mobile login invalidates codes that were already sent.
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
        // Reject pending challenges whenever account credentials, contact, or OTP policy changed after issue (A07).
        boolean policyStillMatches = OtpChallenge.PURPOSE_MOBILE_ONLY.equals(challenge.getPurpose())
                ? (user.getEffectiveOtpMode() == OtpMode.ONLY && user.getMobile() != null && !user.getMobile().isBlank())
                : (user.getEffectiveOtpMode() == OtpMode.SECOND_STEP);
        if (challenge.getSecurityVersion() != user.getSecurityVersion() || !policyStillMatches) {
            challenge.setCancelled(true);
            challengeRepository.save(challenge);
            return VerifyResult.fail(false, "تنظیمات امنیتی حساب تغییر کرده است. لطفاً دوباره وارد شوید.");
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

    /** Commits the challenge, calls the webhook without a database connection, and cancels the challenge on failure. */
    private StartResult issueAndDispatch(String requestId, User user, String sessionId, String purpose,
                                         String maskedDestination, AppSettingService.OtpWebhookSettings cfg) {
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
        // Re-check live user state & securityVersion inside the commit transaction so async dispatches cannot
        // persist a challenge after an account policy change or disable (A07).
        Long freshVersion = transaction.execute(status -> {
            User fresh = userRepository.findById(user.getId()).orElse(null);
            if (fresh == null || !fresh.isEnabled()) {
                return null;
            }
            boolean eligible = OtpChallenge.PURPOSE_MOBILE_ONLY.equals(purpose)
                    ? (fresh.getEffectiveOtpMode() == OtpMode.ONLY && fresh.getMobile() != null && !fresh.getMobile().isBlank())
                    : (fresh.getEffectiveOtpMode() == OtpMode.SECOND_STEP);
            if (!eligible) {
                return null;
            }
            challenge.setSecurityVersion(fresh.getSecurityVersion());
            challengeRepository.cancelActiveByUserId(fresh.getId());
            challengeRepository.save(challenge);
            return fresh.getSecurityVersion();
        });
        if (freshVersion == null) {
            return StartResult.fail("policy_changed", "امکان ارسال کد برای این حساب وجود ندارد.");
        }

        OtpWebhookClient.Payload payload = new OtpWebhookClient.Payload(
                requestId,
                code,
                user.getMobile(),
                OtpChallenge.PURPOSE_SECOND_STEP.equals(purpose) ? user.getEmail() : null,
                CODE_TTL_SECONDS,
                purpose
        );
        boolean accepted = false;
        try {
            accepted = webhookClient.send(cfg, payload).accepted();
        } finally {
            if (!accepted) {
                transaction.executeWithoutResult(status -> challengeRepository.cancelById(requestId));
            }
        }
        if (!accepted) {
            log.warn("OTP delivery failed: user={}, purpose={}", user.getUsername(), purpose);
            return StartResult.fail("unavailable", "ارسال کد یک‌بارمصرف با خطا مواجه شد. لطفاً با مدیر سامانه تماس بگیرید.");
        }
        return StartResult.ok(requestId, maskedDestination);
    }

    /** Removes idle addresses and old challenges. The limits need only the challenges of the last minutes. */
    @Scheduled(fixedDelay = 10, initialDelay = 10, timeUnit = TimeUnit.MINUTES)
    void removeExpired() {
        ipRequests.purge();
        transaction.executeWithoutResult(status -> challengeRepository.deleteExpiredBefore(LocalDateTime.now().minusDays(1)));
    }

    @PreDestroy
    void stopDispatcher() {
        dispatcher.shutdown();
    }

    private String hashChallengeCode(String challengeId, String code) {
        return OtpCryptoUtil.hmacSha256Hex(appSettingService.otpHashKey(), challengeId + ":" + code);
    }

    private boolean isInResendCooldown(Long userId, int seconds) {
        return challengeRepository.findTopByUserIdOrderByCreatedAtDesc(userId)
                .map(last -> Duration.between(last.getCreatedAt(), LocalDateTime.now()).getSeconds() < seconds)
                .orElse(false);
    }

    private boolean allowUserRequest(Long userId) {
        LocalDateTime since = LocalDateTime.now().minusMinutes(RATE_WINDOW_MINUTES);
        return challengeRepository.countByUserIdAndCreatedAtAfter(userId, since) < MAX_REQUESTS_PER_USER_WINDOW;
    }

    private boolean allowIpRequest(String remoteIp) {
        return ipRequests.allow(remoteIp == null || remoteIp.isBlank() ? "unknown" : remoteIp.trim(), MAX_REQUESTS_PER_IP_WINDOW);
    }
}
