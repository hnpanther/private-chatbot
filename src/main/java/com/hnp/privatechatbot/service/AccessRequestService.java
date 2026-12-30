package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.dto.DocumentLimit;
import com.hnp.privatechatbot.dto.PageView;
import com.hnp.privatechatbot.dto.UserCreateRequest;
import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.entity.OtpMode;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.repository.ChatBotRepository;
import com.hnp.privatechatbot.repository.ChatbotAccessRepository;
import com.hnp.privatechatbot.repository.ChatbotAccessRepository.Request;
import com.hnp.privatechatbot.repository.RoleRepository;
import com.hnp.privatechatbot.repository.UserRepository;
import com.hnp.privatechatbot.util.OtpCryptoUtil;
import com.hnp.privatechatbot.util.SlidingWindow;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageImpl;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * Self-registration: a person asks for access to a chatbot, a manager of that chatbot decides, and an approved person
 * signs in with a one-time code. The first code proves that the mobile number belongs to them.
 *
 * <p>{@code app.registration.enabled} switches everything off on the server. The public form also needs sign-in with
 * a mobile number, because a new account has no other way to sign in.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class AccessRequestService {

    private final ChatbotAccessRepository access;
    private final ChatbotAccessService accessService;
    private final ChatBotRepository chatBots;
    private final UserRepository users;
    private final RoleRepository roles;
    private final UserService userService;
    private final OtpAuthService otp;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private AppSettingService appSettings;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private OtpWebhookClient webhookClient;

    @Value("${app.registration.enabled:false}")
    private boolean enabled;

    @Value("${app.registration.requests-per-hour:10}")
    private int requestsPerHour = 10;

    @Value("${app.registration.max-pending:500}")
    private int maxPending = 500;

    private final SlidingWindow perAddress = new SlidingWindow(Duration.ofHours(1), 50_000);

    /** Requests of signed-in users, who already have a way to sign in. */
    public boolean isEnabled() {
        return enabled;
    }

    /** The public form. */
    public boolean isPublicFormOpen() {
        return enabled && otp.isMobileLoginEnabled();
    }

    /** Active chatbots that an administrator opened for requests, sorted by public registration label. */
    @Transactional(readOnly = true)
    public List<ChatBot> openChatBots() {
        return chatBots.findAll().stream().filter(bot -> bot.isActive() && bot.isRegistrationOpen())
                .sorted(Comparator.comparing(ChatBot::getRegistrationLabel)).toList();
    }

    /**
     * Backward-compatible overload for callers without an email (deprecated; public form requires email).
     */
    @Transactional
    public void submit(long chatbotId, String fullName, String rawMobile, String note, String address) {
        submit(chatbotId, fullName, null, rawMobile, note, address, false);
    }

    /**
     * Stores a request of a person without a session. Requires a valid unique email, a valid mobile number,
     * and an explanatory request note describing who the applicant is and why access is needed.
     */
    @Transactional
    public void submit(long chatbotId, String fullName, String rawEmail, String rawMobile, String note, String address) {
        submit(chatbotId, fullName, rawEmail, rawMobile, note, address, true);
    }

    private void submit(long chatbotId, String fullName, String rawEmail, String rawMobile, String note,
                        String address, boolean requireEmailAndNote) {
        String mobile = OtpCryptoUtil.normalizeMobile(rawMobile);
        if (mobile == null) {
            throw new IllegalArgumentException("شماره تلفن همراه معتبر را وارد کنید.");
        }
        // Before every answer that depends on stored data, so an address cannot test many numbers or emails.
        if (!perAddress.allow(address, requestsPerHour)) {
            throw new IllegalArgumentException("تعداد درخواست‌ها بیش از حد مجاز است. بعداً دوباره تلاش کنید.");
        }
        // Block public self-registration if the mobile number already belongs to any user or an approved request.
        if (!users.findByMobile(mobile).isEmpty() || access.hasApprovedRequestForMobile(mobile)) {
            throw new IllegalArgumentException(
                    "این شماره تلفن همراه قبلاً در سامانه ثبت شده است. لطفاً با حساب کاربری خود وارد شوید و در صورت نیاز به چت‌بات جدید، از بخش «درخواست دسترسی به چت‌بات» اقدام کنید.");
        }
        String name = name(fullName);
        String email = validateRegistrationEmail(rawEmail, mobile, requireEmailAndNote);
        String cleanNote = requireEmailAndNote ? requiredNote(note) : limited(note);
        ChatBot bot = openChatBot(chatbotId);
        store(bot, null, name, email, mobile, cleanNote);
    }

    /** A signed-in person asks for a further chatbot. */
    @Transactional
    public void submit(User user, long chatbotId, String note) {
        ChatBot bot = openChatBot(chatbotId);
        if (access.memberChatbots(user.getId()).contains(chatbotId)) {
            throw new IllegalArgumentException("شما به این چت‌بات دسترسی دارید.");
        }
        if (!perAddress.allow("user/" + user.getId(), requestsPerHour)) {
            throw new IllegalArgumentException("تعداد درخواست‌ها بیش از حد مجاز است. بعداً دوباره تلاش کنید.");
        }
        store(bot, user.getId(), user.getFullName() == null ? user.getUsername() : user.getFullName(),
                user.getEmail(), user.getMobile(), requiredNote(note));
    }

    private void store(ChatBot bot, Long userId, String name, String email, String mobile, String note) {
        if (access.countPending() >= maxPending) {
            log.warn("Access request refused: {} requests are waiting for a review", maxPending);
            throw new IllegalArgumentException("در حال حاضر درخواست تازه پذیرفته نمی‌شود. بعداً دوباره تلاش کنید.");
        }
        boolean created = access.createRequest(bot.getId(), userId, name, email, mobile, note);
        log.info("Access request {}: chatbotId={}, mobile={}", created ? "stored" : "repeated", bot.getId(), OtpCryptoUtil.maskMobile(mobile));
    }

    private ChatBot openChatBot(long id) {
        return chatBots.findById(id).filter(bot -> bot.isActive() && bot.isRegistrationOpen())
                .orElseThrow(() -> new IllegalArgumentException("این چت‌بات درخواست دسترسی نمی‌پذیرد."));
    }

    public List<Request> requestsOf(User user) {
        return access.requestsOf(user.getId());
    }

    // ── Review ────────────────────────────────────────────────────────────────

    /** One page of requests for the chatbots in {@code scope}. */
    @Transactional(readOnly = true)
    public PageView<Request> requests(Collection<ChatBot> scope, String status, String q, int page) {
        List<Long> ids = scope.stream().map(ChatBot::getId).toList();
        return PageView.load(q, page, p -> new PageImpl<>(access.requests(ids, status, q, p.getPageSize(), p.getOffset()), p,
                access.countRequests(ids, status, q)));
    }

    @Transactional(readOnly = true)
    public long pending(Collection<ChatBot> scope) {
        return access.countRequests(scope.stream().map(ChatBot::getId).toList(), "PENDING", "");
    }

    /**
     * Gives access. The request of a signed-in person adds the chatbot to that account, whose sign-in method, groups and
     * state are not changed. A public request gets a new account that can only sign in with a one-time code, and is
     * refused when its mobile number has an account by now. That person asks again after signing in.
     */
    @Transactional
    public void approve(User actor, long requestId, DocumentLimit limit, String note) {
        approveAndResolveMobile(actor, requestId, limit, note);
    }

    /**
     * Approves a pending access request inside a DB transaction and returns the applicant's normalized mobile
     * number (if available) so optional activation SMS delivery can run after the DB transaction commits.
     */
    @Transactional
    public String approveAndResolveMobile(User actor, long requestId, DocumentLimit limit, String note) {
        if (!enabled) {
            throw new IllegalStateException("قابلیت ثبت‌نام و درخواست عضویت در تنظیمات سرور غیرفعال است.");
        }
        Request request = pendingRequest(actor, requestId);
        // Revalidate that the chatbot is still active and open for registration at approval time (A28).
        ChatBot bot = chatBots.findById(request.chatbotId()).orElse(null);
        if (bot == null || !bot.isActive() || !bot.isRegistrationOpen()) {
            throw new IllegalStateException("این چت‌بات دیگر فعال یا باز برای پذیرش درخواست عضویت نیست.");
        }
        accessService.requireLimit(request.chatbotId(), limit);
        User person;
        if (request.userId() != null) {
            person = users.findById(request.userId())
                    .orElseThrow(() -> new IllegalArgumentException("این حساب دیگر وجود ندارد."));
        } else {
            // Public self-registration creates an OTP-only account; refuse approval if mobile OTP login was turned off (A28).
            if (!otp.isMobileLoginEnabled()) {
                throw new IllegalStateException("ورود با شماره تلفن همراه (OTP) غیرفعال شده است و امکان ایجاد حساب جدید بدون رمز عبور وجود ندارد.");
            }
            if (!users.findByMobile(request.mobile()).isEmpty() || access.hasApprovedRequestForMobile(request.mobile())) {
                throw new IllegalStateException("برای این شماره تلفن همراه قبلاً حساب کاربری یا درخواست تأییدشده در سامانه ثبت شده است.");
            }
            person = register(request);
        }
        if (!person.isEnabled()) {
            throw new IllegalStateException("حساب این شخص غیرفعال است. ابتدا مدیر سامانه باید آن را فعال کند.");
        }
        accessService.grant(actor, request.chatbotId(), person, limit);
        access.decide(requestId, "APPROVED", person.getId(), actor.getUsername(), limited(note));
        log.info("Access request approved: id={}, userId={}, actor={}", requestId, person.getId(), actor.getUsername());
        return person.getMobile() != null && !person.getMobile().isBlank() ? person.getMobile() : request.mobile();
    }

    /**
     * Builds the activation SMS message text: uses {@code customMessage} when provided, or the standard
     * Persian activation template followed by the official company name on the next line when configured.
     */
    public static String buildActivationSmsMessage(String customMessage, String companyName) {
        if (customMessage != null && !customMessage.isBlank()) {
            String trimmed = customMessage.strip();
            return trimmed.length() <= 500 ? trimmed : trimmed.substring(0, 500);
        }
        String base = "با سلام\nحساب کاربری شما فعال گردید. با شماره همراه خود میتوانید وارد شوید.";
        String org = companyName == null ? "" : companyName.strip();
        return org.isEmpty() ? base : base + "\n" + org;
    }

    /** Preview of the default activation SMS using the currently configured official company name. */
    public String defaultActivationSmsPreview() {
        String company = appSettings != null ? appSettings.brand().companyName() : "";
        return buildActivationSmsMessage(null, company);
    }

    /**
     * Sends an account-activation SMS notification through the configured OTP webhook.
     * Intentionally non-transactional so no database connection is held during outbound HTTP I/O.
     */
    public OtpWebhookClient.DeliveryResult sendActivationSms(String mobile, String customMessage) {
        if (mobile == null || mobile.isBlank()) {
            return new OtpWebhookClient.DeliveryResult(false, 0, "شماره تلفن همراه برای این کاربر ثبت نشده است");
        }
        if (appSettings == null || webhookClient == null) {
            return new OtpWebhookClient.DeliveryResult(false, 0, "سرویس وب‌هوک در دسترس نیست");
        }
        AppSettingService.OtpWebhookSettings cfg = appSettings.getOtpWebhookSettings();
        if (!cfg.enabled() || cfg.url() == null || cfg.url().isBlank()) {
            return new OtpWebhookClient.DeliveryResult(false, 0, "وب‌هوک OTP در تنظیمات سامانه فعال نیست");
        }
        String companyName = appSettings.brand().companyName();
        String message = buildActivationSmsMessage(customMessage, companyName);
        try {
            return webhookClient.sendNotification(cfg, new OtpWebhookClient.NotificationPayload(
                    UUID.randomUUID().toString(),
                    mobile,
                    message,
                    companyName,
                    "ACCOUNT_ACTIVATED"
            ));
        } catch (IllegalArgumentException ex) {
            return new OtpWebhookClient.DeliveryResult(false, 0, ex.getMessage());
        }
    }

    @Transactional
    public void reject(User actor, long requestId, String note) {
        Request request = pendingRequest(actor, requestId);
        access.decide(requestId, "REJECTED", request.userId(), actor.getUsername(), limited(note));
        log.info("Access request rejected: id={}, actor={}", requestId, actor.getUsername());
    }

    private Request pendingRequest(User actor, long id) {
        Request request = access.lockRequest(id).orElseThrow(() -> new IllegalArgumentException("این درخواست پیدا نشد."));
        accessService.requireReviewer(actor, request.chatbotId());
        if (!"PENDING".equals(request.status())) {
            throw new IllegalStateException("این درخواست قبلاً بررسی شده است.");
        }
        return request;
    }

    private User register(Request request) {
        UserCreateRequest account = new UserCreateRequest();
        // Default username is the normalized mobile number (with unique fallback if already taken as a username).
        account.setUsername(users.existsByUsernameIgnoreCase(request.mobile())
                ? request.mobile() + "-" + request.id() : request.mobile());
        account.setFullName(request.fullName());
        account.setEmail(request.email());
        account.setMobile(request.mobile());
        account.setLoginType(User.LOGIN_TYPE_LOCAL_ONLY);
        account.setOtpMode(OtpMode.ONLY);
        // Never shown to anybody. The account signs in with a one-time code only.
        account.setPassword(UUID.randomUUID().toString());
        account.setRoleIds(Set.of(roles.findByName("ROLE_USER").orElseThrow().getId()));
        return userService.createUser(account);
    }

    private String validateRegistrationEmail(String rawEmail, String normalizedMobile, boolean required) {
        String clean = OtpCryptoUtil.normalizeEmail(rawEmail);
        if (clean == null) {
            if (required) {
                throw new IllegalArgumentException("وارد کردن ایمیل معتبر الزامی است.");
            }
            return null;
        }
        // Reject email belonging to a different existing account or pending request.
        List<User> emailOwners = users.findByEmailIgnoreCase(clean);
        boolean ownedByOtherUser = emailOwners.stream()
                .anyMatch(u -> u.getMobile() == null || !u.getMobile().equals(normalizedMobile));
        if (ownedByOtherUser || access.hasPendingEmailConflict(clean, normalizedMobile)) {
            throw new IllegalArgumentException("این ایمیل قبلاً در سامانه ثبت شده است.");
        }
        return clean;
    }

    private static String requiredNote(String note) {
        String text = note == null ? "" : note.strip();
        if (text.length() < 10) {
            throw new IllegalArgumentException("شرح درخواست الزامی است (حداقل ۱۰ نویسه دربارهٔ معرفی خود و دلیل نیاز بنویسید).");
        }
        return text.substring(0, Math.min(500, text.length()));
    }

    private static String name(String fullName) {
        String name = fullName == null ? "" : fullName.strip().replaceAll("\\s+", " ");
        if (name.length() < 3 || name.length() > 150) {
            throw new IllegalArgumentException("نام و نام خانوادگی را وارد کنید.");
        }
        return name;
    }

    private static String limited(String note) {
        String text = note == null ? "" : note.strip();
        return text.isEmpty() ? null : text.substring(0, Math.min(500, text.length()));
    }

    @Scheduled(fixedDelay = 1, initialDelay = 1, timeUnit = TimeUnit.HOURS)
    void removeIdleAddresses() {
        perAddress.purge();
    }
}
