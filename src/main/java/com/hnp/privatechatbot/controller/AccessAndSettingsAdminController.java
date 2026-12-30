package com.hnp.privatechatbot.controller;

import com.hnp.privatechatbot.dto.PageView;
import com.hnp.privatechatbot.dto.RagCitationDto;
import com.hnp.privatechatbot.entity.AttachmentFormat;
import com.hnp.privatechatbot.entity.ChatbotRoleGrant;
import com.hnp.privatechatbot.entity.ChatMessage;
import com.hnp.privatechatbot.entity.ChatSession;
import com.hnp.privatechatbot.entity.Permission;
import com.hnp.privatechatbot.entity.Role;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.repository.ChatMessageRepository;
import com.hnp.privatechatbot.repository.ChatSessionRepository;
import com.hnp.privatechatbot.service.AdminService;
import com.hnp.privatechatbot.service.AppSettingService;
import com.hnp.privatechatbot.service.ChatAttachmentService;
import com.hnp.privatechatbot.service.ChatService;
import com.hnp.privatechatbot.service.ChatbotDelegationService;
import com.hnp.privatechatbot.service.OtpAuthService;
import com.hnp.privatechatbot.service.OtpWebhookClient;
import com.hnp.privatechatbot.service.PublicChatService;
import com.hnp.privatechatbot.service.RoleService;
import com.hnp.privatechatbot.service.UserService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Admin MVC controller handling:
 * <ul>
 *   <li>{@code /admin/roles} — Default &amp; custom cloneable access groups, granular {@link Permission} matrix,
 *       and group-level daily/monthly token limits</li>
 *   <li>{@code /admin/settings} — Runtime global token quota defaults</li>
 *   <li>{@code /admin/chats} — Administrative conversation audit &amp; monitoring viewer</li>
 *   <li>{@code /admin/attachments} — Private chat files, the conversation they belong to, and disk cleanup</li>
 * </ul>
 */
@Controller
@RequestMapping("/admin")
@RequiredArgsConstructor
@Slf4j
public class AccessAndSettingsAdminController {

    private final RoleService roleService;
    private final AppSettingService appSettingService;
    private final ChatSessionRepository sessionRepository;
    private final ChatMessageRepository messageRepository;
    private final ChatAttachmentService attachments;

    @Autowired(required = false)
    private ChatbotDelegationService chatbotDelegationService;

    @Autowired(required = false)
    private AdminService adminService;

    @Autowired(required = false)
    private UserService userService;

    @Autowired(required = false)
    private OtpWebhookClient otpWebhookClient;

    @Autowired(required = false)
    private OtpAuthService otpAuthService;

    @Autowired(required = false)
    private PublicChatService publicChatService;

    @Autowired(required = false)
    private ChatService chatService;

    // ── Groups / Roles Management (/admin/roles) ──────────────────────────────

    @GetMapping("/roles")
    public String rolesPage(@RequestParam(defaultValue = "") String q,
                            @RequestParam(defaultValue = "0") int page,
                            Model model) {
        List<Role> roles = roleService.findAll();
        Map<String, List<Permission>> groupedPermissions = Arrays.stream(Permission.values())
                .collect(Collectors.groupingBy(
                        Permission::getCategoryFa,
                        LinkedHashMap::new,
                        Collectors.toList()
                ));

        Map<Long, List<ChatbotRoleGrant>> grantsByRole = chatbotDelegationService != null
                ? chatbotDelegationService.grantsByRole()
                : Collections.emptyMap();

        // Compact per-role CSV encoding ("botId:R|S|A;...") for Thymeleaf th:data-botgrants binding
        Map<Long, String> grantTokensByRole = new LinkedHashMap<>();
        for (Role r : roles) {
            List<ChatbotRoleGrant> list = grantsByRole.getOrDefault(r.getId(), Collections.emptyList());
            String encoded = list.stream()
                    .filter(ChatbotRoleGrant::hasAnyCapability)
                    .map(g -> g.getChatBot().getId() + ":"
                            + (g.isCanManageRag() ? "R" : "")
                            + (g.isCanEditSettings() ? "S" : "")
                            + (g.isCanAuditChats() ? "A" : ""))
                    .collect(Collectors.joining(";"));
            grantTokensByRole.put(r.getId(), encoded);
        }

        // Dialogs need every group, so only the table is paged.
        model.addAttribute("roles", roles);
        model.addAttribute("list", PageView.of(roles, q, page, r -> r.getLabel() + " " + r.getName() + " " + r.getDescription()));
        model.addAttribute("groupedPermissions", groupedPermissions);
        model.addAttribute("allPermissions", Permission.values());
        model.addAttribute("attachmentFormats", AttachmentFormat.values());
        model.addAttribute("allChatbots", adminService != null ? adminService.getAllChatBots() : Collections.emptyList());
        model.addAttribute("grantsByRole", grantsByRole);
        model.addAttribute("grantTokensByRole", grantTokensByRole);
        return "admin/roles";
    }

    @PostMapping("/roles/clone")
    public String cloneRole(@RequestParam Long sourceRoleId,
                            @RequestParam String displayName,
                            @RequestParam(required = false) String customCode,
                            @RequestParam(required = false) String description,
                            RedirectAttributes ra) {
        try {
            Role cloned = roleService.cloneRole(sourceRoleId, displayName, customCode, description);
            ra.addFlashAttribute("success", "گروه جدید «" + cloned.getDisplayName() + "» با موفقیت کپی و ایجاد شد؛ اکنون می‌توانید مجوزهای آن را سفارشی کنید.");
        } catch (Exception e) {
            log.warn("Failed cloning role id={}: {}", sourceRoleId, e.getMessage());
            ra.addFlashAttribute("error", e.getMessage());
        }
        return "redirect:/admin/roles";
    }

    @PostMapping("/roles/save")
    public String saveRole(@RequestParam(required = false) Long id,
                           @RequestParam(required = false) String displayName,
                           @RequestParam(required = false) String customCode,
                           @RequestParam(required = false) String description,
                           @RequestParam(required = false) List<Permission> permissions,
                           @RequestParam(required = false) Long dailyTokenLimit,
                           @RequestParam(required = false) Long monthlyTokenLimit,
                           @RequestParam(required = false) Long attachmentMaxMegabytes,
                           @RequestParam(required = false) List<AttachmentFormat> attachmentFormats,
                           @RequestParam(required = false) List<Long> grantRagBotIds,
                           @RequestParam(required = false) List<Long> grantSettingsBotIds,
                           @RequestParam(required = false) List<Long> grantAuditBotIds,
                           RedirectAttributes ra) {
        try {
            Role saved = roleService.saveRole(
                    id,
                    displayName,
                    customCode,
                    description,
                    permissions != null ? permissions : Collections.emptyList(),
                    dailyTokenLimit,
                    monthlyTokenLimit,
                    attachmentMaxMegabytes,
                    attachmentFormats != null ? attachmentFormats : Collections.emptyList()
            );
            if (chatbotDelegationService != null && saved != null) {
                chatbotDelegationService.replaceRoleGrants(
                        saved,
                        buildGrantSpecs(grantRagBotIds, grantSettingsBotIds, grantAuditBotIds));
            }
            ra.addFlashAttribute("success", "تنظیمات، مجوزها و دسترسی‌های اختصاصی چت‌بات گروه با موفقیت ذخیره شد.");
        } catch (Exception e) {
            log.warn("Failed saving role id={}: {}", id, e.getMessage());
            ra.addFlashAttribute("error", e.getMessage());
        }
        return "redirect:/admin/roles";
    }

    @PostMapping("/roles/{id}/delete")
    public String deleteRole(@PathVariable Long id, RedirectAttributes ra) {
        try {
            roleService.deleteCustomRole(id);
            ra.addFlashAttribute("success", "گروه سفارشی با موفقیت حذف شد.");
        } catch (Exception e) {
            ra.addFlashAttribute("error", e.getMessage());
        }
        return "redirect:/admin/roles";
    }

    // ── Global Settings & Default Token Quotas (/admin/settings) ──────────────

    @GetMapping("/settings")
    public String settingsPage(Model model) {
        model.addAttribute("globalDailyLimit", appSettingService.getGlobalDailyTokenLimit());
        model.addAttribute("globalMonthlyLimit", appSettingService.getGlobalMonthlyTokenLimit());
        model.addAttribute("chatArchiveRetentionDays", appSettingService.getChatArchiveRetentionDays());
        model.addAttribute("brand", appSettingService.brand());
        model.addAttribute("otp", appSettingService.getOtpWebhookSettings());
        model.addAttribute("publicChatFeatureAllowed", appSettingService.isPublicChatFeatureAllowed());
        model.addAttribute("publicChat", appSettingService.getPublicChatSettings());
        model.addAttribute("publicToday", publicChatService != null
                ? publicChatService.todaySummary()
                : new PublicChatService.TodaySummary(0L, 0L));
        return "admin/settings";
    }

    /** Saves global limits and master switch for isolated public (unauthenticated) chatbots. */
    @PostMapping("/settings/public-chat")
    public String savePublicChatSettings(@RequestParam(defaultValue = "false") boolean publicEnabled,
                                         @RequestParam(defaultValue = "8000") Long publicSessionTokenLimit,
                                         @RequestParam(defaultValue = "200000") Long publicGlobalDailyTokenLimit,
                                         @RequestParam(defaultValue = "50000") Long publicBotDailyTokenLimit,
                                         @RequestParam(defaultValue = "20") Integer publicIpRequestsPerHour,
                                         @RequestParam(defaultValue = "3") Integer publicMaxConcurrent,
                                         @RequestParam(defaultValue = "2000") Integer publicMaxMessageChars,
                                         @RequestParam(defaultValue = "1024") Integer publicMaxOutputTokens,
                                         @RequestParam(defaultValue = "6") Integer publicMaxHistoryTurns,
                                         Authentication authentication,
                                         RedirectAttributes ra) {
        String actor = authentication != null ? authentication.getName() : "admin";
        try {
            appSettingService.updatePublicChatSettings(
                    publicEnabled,
                    publicSessionTokenLimit,
                    publicGlobalDailyTokenLimit,
                    publicBotDailyTokenLimit,
                    publicIpRequestsPerHour,
                    publicMaxConcurrent,
                    publicMaxMessageChars,
                    publicMaxOutputTokens,
                    publicMaxHistoryTurns,
                    actor);
            ra.addFlashAttribute("success", "تنظیمات و محدودیت‌های چت‌بات‌های عمومی با موفقیت ذخیره شد.");
        } catch (IllegalStateException ex) {
            ra.addFlashAttribute("error", ex.getMessage());
        }
        return "redirect:/admin/settings";
    }

    /** Saves Phase 14 OTP webhook settings (encrypting any newly supplied signing secret at rest). */
    @PostMapping("/settings/otp")
    public String saveOtpSettings(@RequestParam(defaultValue = "false") boolean otpEnabled,
                                  @RequestParam(defaultValue = "false") boolean otpMobileLoginEnabled,
                                  @RequestParam(required = false) String otpUrl,
                                  @RequestParam(required = false) String otpSecret,
                                  @RequestParam(defaultValue = "false") boolean clearOtpSecret,
                                  @RequestParam(defaultValue = "10") Integer otpTimeoutSeconds,
                                  @RequestParam(required = false) String otpAllowedHosts,
                                  Authentication authentication,
                                  RedirectAttributes ra) {
        String actor = authentication != null ? authentication.getName() : "admin";
        try {
            if ((otpEnabled || (otpUrl != null && !otpUrl.isBlank())) && otpWebhookClient != null) {
                otpWebhookClient.validateTargetUri(otpUrl, otpAllowedHosts);
            }
            appSettingService.updateOtpWebhookSettings(
                    otpEnabled, otpMobileLoginEnabled, otpUrl, otpSecret, clearOtpSecret,
                    otpTimeoutSeconds, otpAllowedHosts, actor);
            ra.addFlashAttribute("success", "تنظیمات وب‌هوک کد یک‌بارمصرف (OTP) با موفقیت ذخیره شد.");
        } catch (IllegalArgumentException ex) {
            ra.addFlashAttribute("error", ex.getMessage());
        }
        return "redirect:/admin/settings";
    }

    /** Sends a signed test payload to the configured OTP webhook endpoint. */
    @PostMapping("/settings/otp/test")
    public String testOtpWebhook(@RequestParam(required = false) String testMobile,
                                 RedirectAttributes ra) {
        if (otpAuthService == null) {
            ra.addFlashAttribute("error", "سرویس OTP در دسترس نیست.");
            return "redirect:/admin/settings";
        }
        try {
            OtpWebhookClient.DeliveryResult result = otpAuthService.sendAdminTest(testMobile);
            if (result.accepted()) {
                ra.addFlashAttribute("success", "درخواست تست وب‌هوک با موفقیت پذیرفته شد (HTTP " + result.statusCode() + ").");
            } else {
                ra.addFlashAttribute("error", "وب‌هوک درخواست تست را نپذیرفت: " + result.reason());
            }
        } catch (IllegalArgumentException ex) {
            ra.addFlashAttribute("error", ex.getMessage());
        }
        return "redirect:/admin/settings";
    }

    @PostMapping("/settings/save")
    public String saveSettings(@RequestParam(defaultValue = "0") Long globalDailyLimit,
                               @RequestParam(defaultValue = "0") Long globalMonthlyLimit,
                               Authentication authentication,
                               RedirectAttributes ra) {
        String actor = authentication != null ? authentication.getName() : "admin";
        appSettingService.updateGlobalTokenLimits(globalDailyLimit, globalMonthlyLimit, actor);
        ra.addFlashAttribute("success", "تنظیمات محدودیت توکن سراسری با موفقیت ذخیره شد.");
        return "redirect:/admin/settings";
    }

    /** Saves retention days for user-deleted conversations kept in the ROLE_ADMIN archive. */
    @PostMapping("/settings/chat-archive")
    public String saveChatArchiveSettings(@RequestParam int chatArchiveRetentionDays,
                                          Authentication authentication,
                                          RedirectAttributes ra) {
        String actor = authentication != null ? authentication.getName() : "admin";
        try {
            appSettingService.updateChatArchiveRetentionDays(chatArchiveRetentionDays, actor);
            String msg;
            if (chatArchiveRetentionDays == 0) {
                msg = "ذخیره شد: مکالمات حذف‌شده توسط کاربران بلافاصله به‌طور کامل پاک می‌شوند (بدون آرشیو).";
            } else if (chatArchiveRetentionDays == -1) {
                msg = "ذخیره شد: مکالمات حذف‌شده به‌صورت دائمی در آرشیو مدیر سیستم نگهداری می‌شوند (بدون پاک‌سازی خودکار).";
            } else {
                msg = "ذخیره شد: مکالمات حذف‌شده حداکثر " + chatArchiveRetentionDays
                        + " روز در آرشیو مدیر سیستم نگهداری شده و هر شب توسط جاب پاک‌سازی می‌شوند.";
            }
            ra.addFlashAttribute("success", msg);
        } catch (IllegalArgumentException ex) {
            ra.addFlashAttribute("error", ex.getMessage());
        }
        return "redirect:/admin/settings";
    }

    /** Stores the product name, tagline, and optional login mark. */
    @PostMapping("/settings/brand")
    public String saveBrand(@RequestParam(required = false) String brandTitle,
                            @RequestParam(required = false) String brandSubtitle,
                            @RequestParam(required = false) String brandCompanyName,
                            @RequestParam(required = false) MultipartFile logo,
                            @RequestParam(defaultValue = "false") boolean removeLogo,
                            Authentication authentication,
                            RedirectAttributes ra) {
        String actor = authentication != null ? authentication.getName() : "admin";
        try {
            byte[] bytes = logo != null && !logo.isEmpty() ? logo.getBytes() : null;
            appSettingService.updateBrand(brandTitle, brandSubtitle, brandCompanyName, bytes, removeLogo, actor);
            ra.addFlashAttribute("success", "نام، عنوان رسمی شرکت و لوگوی سامانه ذخیره شد.");
        } catch (IllegalArgumentException ex) {
            ra.addFlashAttribute("error", ex.getMessage());
        } catch (Exception ex) {
            log.warn("Brand settings could not be saved: {}", ex.getClass().getSimpleName());
            ra.addFlashAttribute("error", "ذخیرهٔ لوگو ممکن نشد");
        }
        return "redirect:/admin/settings";
    }

    // ── Chat Audit & Monitoring (/admin/chats) ────────────────────────────────

    @GetMapping("/chats")
    public String auditChatsPage(@RequestParam(required = false) Long sessionId,
                                 @RequestParam(defaultValue = "active") String view,
                                 @RequestParam(defaultValue = "") String q,
                                 @RequestParam(required = false) Long botId,
                                 @RequestParam(defaultValue = "0") int page,
                                 Model model, Authentication authentication) {
        boolean isAdmin = isFullSystemAdmin(authentication);
        boolean archivedView = "archived".equalsIgnoreCase(view);
        if (archivedView && !isAdmin) {
            throw new AccessDeniedException("مشاهده آرشیو مکالمات حذف‌شده فقط در اختیار مدیر سیستم است");
        }
        boolean globalAudit = hasGlobalChatAuditAuthority(authentication);
        java.util.Set<Long> scopedBotIds = Collections.emptySet();

        if (!globalAudit) {
            User actor = (userService != null && authentication != null && authentication.getName() != null)
                    ? userService.findByUsername(authentication.getName())
                    : null;
            scopedBotIds = (chatbotDelegationService != null && actor != null)
                    ? chatbotDelegationService.chatAuditableChatbotIds(actor)
                    : Collections.emptySet();
            if (scopedBotIds.isEmpty()) {
                throw new AccessDeniedException("شما مجوز نظارت بر مکالمات این بخش را ندارید");
            }
        }
        java.util.Set<Long> permittedBotIds = globalAudit ? null : scopedBotIds;
        model.addAttribute("sessions", PageView.load(q, page,
                pageable -> archivedView
                        ? sessionRepository.searchForAudit(q, permittedBotIds, botId, true, pageable)
                        : sessionRepository.searchForAudit(q, permittedBotIds, botId, pageable)));
        model.addAttribute("botId", botId);
        model.addAttribute("view", archivedView ? "archived" : "active");
        model.addAttribute("canViewArchive", isAdmin);
        model.addAttribute("archivedCount", isAdmin ? sessionRepository.countByArchivedAtIsNotNull() : 0L);
        model.addAttribute("chatArchiveRetentionDays", isAdmin ? appSettingService.getChatArchiveRetentionDays() : 0);
        // A delegated auditor is offered only the chatbots of the grant.
        List<com.hnp.privatechatbot.entity.ChatBot> bots = adminService == null ? List.of() : adminService.getAllChatBots();
        model.addAttribute("chatbots", bots.stream()
                .filter(bot -> permittedBotIds == null || permittedBotIds.contains(bot.getId())).toList());

        ChatSession inspectedSession = null;
        List<ChatMessage> inspectedMessages = Collections.emptyList();
        if (sessionId != null) {
            inspectedSession = sessionRepository.findForAuditById(sessionId).orElse(null);
            if (inspectedSession != null) {
                if (inspectedSession.isArchived() && !isAdmin) {
                    throw new AccessDeniedException("مشاهده مکالمات آرشیوشده فقط در اختیار مدیر سیستم است");
                }
                if (!globalAudit && (inspectedSession.getChatBot() == null
                        || !scopedBotIds.contains(inspectedSession.getChatBot().getId()))) {
                    throw new AccessDeniedException("شما مجوز مشاهده گفتگوهای این چت‌بات را ندارید");
                }
                inspectedMessages = messageRepository.findBySessionOrderByCreatedAtAsc(inspectedSession);
            }
        }

        model.addAttribute("inspectedSession", inspectedSession);
        model.addAttribute("scopedChatAudit", !globalAudit);
        // Audit access alone does not grant the administrator's retrieval diagnostics.
        Map<Long, List<RagCitationDto>> evidence = new LinkedHashMap<>();
        if (isAdmin) {
            for (ChatMessage message : inspectedMessages) {
                var sources = attachments.availableCitations(null, RagCitationDto.fromJson(message.getRagSources()), true);
                if (!sources.isEmpty()) evidence.put(message.getId(), sources);
            }
        }
        model.addAttribute("auditSources", evidence);
        model.addAttribute("inspectedMessages", inspectedMessages);
        return "admin/chats";
    }

    /** Permanently deletes one archived conversation and its private attachments (ROLE_ADMIN only). */
    @PostMapping("/chats/{id}/purge")
    public String purgeArchivedSession(@PathVariable Long id,
                                       @RequestParam(required = false) String q,
                                       @RequestParam(required = false) Long botId,
                                       @RequestParam(defaultValue = "0") int page,
                                       Authentication authentication,
                                       RedirectAttributes ra) {
        if (!isFullSystemAdmin(authentication)) {
            throw new AccessDeniedException("پاک‌سازی دائمی آرشیو مکالمات فقط در اختیار مدیر سیستم است");
        }
        String actor = authentication != null ? authentication.getName() : "admin";
        try {
            boolean deleted = chatService != null && chatService.permanentlyDeleteArchivedSession(id, actor);
            if (deleted) {
                ra.addFlashAttribute("success", "مکالمه آرشیوشده به همراه پیام‌ها و فایل‌های پیوست آن به‌طور کامل حذف شد.");
            } else {
                ra.addFlashAttribute("error", "این مکالمه پیش‌تر حذف شده است.");
            }
        } catch (IllegalStateException ex) {
            ra.addFlashAttribute("error", ex.getMessage());
        }
        ra.addAttribute("view", "archived");
        if (q != null && !q.isBlank()) {
            ra.addAttribute("q", q);
        }
        if (botId != null) {
            ra.addAttribute("botId", botId);
        }
        if (page > 0) {
            ra.addAttribute("page", page);
        }
        return "redirect:/admin/chats";
    }

    /** Lists every user's private files and the conversation each one belongs to. */
    @GetMapping("/attachments")
    public String attachmentsPage(@RequestParam(required = false) String q,
                                  @RequestParam(defaultValue = "0") int page,
                                  Model model, Authentication authentication) {
        ChatAttachmentService.AdminAttachmentListing listing =
                attachments.listForAdmin(q, page, isFullSystemAdmin(authentication));
        model.addAttribute("files", listing.rows());
        model.addAttribute("totalFiles", listing.totalFiles());
        model.addAttribute("totalBytesLabel", listing.totalBytesLabel());
        model.addAttribute("matched", listing.matched());
        model.addAttribute("page", listing.page());
        model.addAttribute("totalPages", listing.totalPages());
        model.addAttribute("query", listing.query());
        model.addAttribute("retentionDays", appSettingService.getAttachmentRetentionDays());
        return "admin/attachments";
    }

    /** Deletes one private file from disk. The conversation transcript is left in place. */
    @PostMapping("/attachments/{id}/delete")
    public String deleteAttachment(@PathVariable String id,
                                   @RequestParam(required = false) String q,
                                   @RequestParam(defaultValue = "0") int page,
                                   Authentication authentication,
                                   RedirectAttributes ra) {
        String actor = authentication != null ? authentication.getName() : "admin";
        boolean fullAdmin = isFullSystemAdmin(authentication);
        try {
            attachments.deleteByAdmin(id, actor, fullAdmin);
            ra.addFlashAttribute("success", "فایل از دیسک و از گفتگو حذف شد. متن مکالمه باقی می‌ماند.");
        } catch (SecurityException ex) {
            throw new AccessDeniedException(ex.getMessage(), ex);
        } catch (IllegalArgumentException ex) {
            ra.addFlashAttribute("error", ex.getMessage());
        }
        if (q != null && !q.isBlank()) {
            ra.addAttribute("q", q);
        }
        if (page > 0) {
            ra.addAttribute("page", page);
        }
        return "redirect:/admin/attachments";
    }

    /** Deletes the selected private files. A file that is already gone does not stop the others. */
    @PostMapping("/attachments/delete")
    public String deleteAttachments(@RequestParam List<String> ids,
                                    @RequestParam(required = false) String q,
                                    @RequestParam(defaultValue = "0") int page,
                                    Authentication authentication,
                                    RedirectAttributes ra) {
        String actor = authentication != null ? authentication.getName() : "admin";
        boolean fullAdmin = isFullSystemAdmin(authentication);
        int deleted = 0;
        int failed = 0;
        for (String id : new java.util.LinkedHashSet<>(ids)) {
            try {
                attachments.deleteByAdmin(id, actor, fullAdmin);
                deleted++;
            } catch (RuntimeException ex) {
                failed++;
                log.warn("Selected attachment could not be deleted: id={}, reason={}", id, ex.getMessage());
            }
        }
        if (deleted > 0) {
            ra.addFlashAttribute("success", deleted + " فایل حذف شد. متن مکالمه‌ها باقی می‌ماند.");
        }
        if (failed > 0) {
            ra.addFlashAttribute("error", failed + " فایل حذف نشد یا از قبل حذف شده بود.");
        }
        if (q != null && !q.isBlank()) {
            ra.addAttribute("q", q);
        }
        if (page > 0) {
            ra.addAttribute("page", page);
        }
        return "redirect:/admin/attachments";
    }

    /** Stores how long private files are kept. The scheduled cleanup applies the new period. */
    @PostMapping("/attachments/retention")
    public String saveAttachmentRetention(@RequestParam int days,
                                          Authentication authentication,
                                          RedirectAttributes ra) {
        String actor = authentication != null ? authentication.getName() : "admin";
        try {
            appSettingService.updateAttachmentRetentionDays(days, actor);
            ra.addFlashAttribute("success", days == 0
                    ? "حذف خودکار خاموش شد. پیوست‌ها تا حذف دستی باقی می‌مانند."
                    : "ذخیره شد. پیوست‌های قدیمی‌تر از " + days + " روز به‌طور خودکار حذف می‌شوند.");
        } catch (IllegalArgumentException ex) {
            ra.addFlashAttribute("error", ex.getMessage());
        }
        return "redirect:/admin/attachments";
    }

    private static boolean isFullSystemAdmin(Authentication auth) {
        return auth != null && auth.getAuthorities().stream()
                .anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()));
    }

    private static boolean hasGlobalChatAuditAuthority(Authentication auth) {
        return auth != null && auth.getAuthorities().stream()
                .anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority())
                        || "PERM_ADMIN_AUDIT_CHATS".equals(a.getAuthority()));
    }

    private static List<ChatbotDelegationService.GrantSpec> buildGrantSpecs(List<Long> ragBotIds,
                                                                            List<Long> settingsBotIds,
                                                                            List<Long> auditBotIds) {
        java.util.Set<Long> rag = ragBotIds != null ? new java.util.HashSet<>(ragBotIds) : Collections.emptySet();
        java.util.Set<Long> settings = settingsBotIds != null ? new java.util.HashSet<>(settingsBotIds) : Collections.emptySet();
        java.util.Set<Long> audit = auditBotIds != null ? new java.util.HashSet<>(auditBotIds) : Collections.emptySet();

        java.util.Set<Long> union = new java.util.LinkedHashSet<>();
        union.addAll(rag);
        union.addAll(settings);
        union.addAll(audit);

        List<ChatbotDelegationService.GrantSpec> specs = new java.util.ArrayList<>(union.size());
        for (Long botId : union) {
            if (botId != null) {
                specs.add(new ChatbotDelegationService.GrantSpec(
                        botId, rag.contains(botId), settings.contains(botId), audit.contains(botId)));
            }
        }
        return specs;
    }
}
