package com.hnp.privatechatbot.controller;

import com.hnp.privatechatbot.dto.DocumentLimit;
import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.repository.ChatbotAccessRepository.DocumentItem;
import com.hnp.privatechatbot.repository.ChatbotAccessRepository.Person;
import com.hnp.privatechatbot.service.AccessRequestService;
import com.hnp.privatechatbot.service.ChatbotAccessService;
import com.hnp.privatechatbot.service.UserService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Requests for access and members of chatbots. The full administrator sees every chatbot, and a chatbot manager only
 * the own ones. The services check the chatbot of every single action again.
 */
@Controller
@RequestMapping("/admin/access")
@RequiredArgsConstructor
@Slf4j
public class AccessAdminController {

    private static final String PAGE = "redirect:/admin/access";
    private static final Set<String> STATES = Set.of("PENDING", "APPROVED", "REJECTED");

    private final ChatbotAccessService access;
    private final AccessRequestService requests;
    private final UserService users;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.hnp.privatechatbot.repository.RoleRepository roleRepository;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.hnp.privatechatbot.repository.DepartmentRepository departmentRepository;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.hnp.privatechatbot.service.AppSettingService appSettings;

    @GetMapping
    public String page(@RequestParam(defaultValue = "requests") String view,
                       @RequestParam(defaultValue = "PENDING") String state,
                       @RequestParam(required = false) Long botId,
                       @RequestParam(defaultValue = "") String q,
                       @RequestParam(defaultValue = "0") int page,
                       Authentication authentication, Model model) {
        List<ChatBot> all = access.reviewableChatBots(actor(authentication));
        List<ChatBot> shown = botId == null ? all : all.stream().filter(bot -> bot.getId().equals(botId)).toList();
        boolean members = "members".equals(view);
        boolean rolesView = "roles".equals(view);
        boolean deptsView = "departments".equals(view);
        String status = STATES.contains(state) ? state : "PENDING";
        if (members) {
            var rows = access.members(shown, q, page);
            model.addAttribute("rows", rows);
            model.addAttribute("memberCategories", access.categoriesByMember(rows.rows()));
            model.addAttribute("memberDocuments", access.documentsByMember(rows.rows()));
        } else if (rolesView) {
            var rows = access.roleLimits(shown, q, page);
            model.addAttribute("rows", rows);
            model.addAttribute("roleLimitCategories", access.categoriesByRoleLimit(rows.rows()));
            model.addAttribute("roleLimitDocuments", access.documentsByRoleLimit(rows.rows()));
        } else if (deptsView) {
            var rows = access.departmentAccess(shown, q, page);
            model.addAttribute("rows", rows);
            model.addAttribute("deptAccessCategories", access.categoriesByDepartmentAccess(rows.rows()));
            model.addAttribute("deptAccessDocuments", access.documentsByDepartmentAccess(rows.rows()));
        } else {
            model.addAttribute("rows", requests.requests(shown, status, q, page));
        }
        model.addAttribute("view", members ? "members" : rolesView ? "roles" : deptsView ? "departments" : "requests");
        model.addAttribute("state", status);
        model.addAttribute("botId", botId);
        model.addAttribute("chatbots", all);
        model.addAttribute("categories", access.categories());
        if (roleRepository != null) {
            model.addAttribute("roles", roleRepository.findAll().stream()
                    .filter(r -> !"ROLE_ADMIN".equals(r.getName())).toList());
        }
        if (departmentRepository != null) {
            model.addAttribute("departments", departmentRepository.findAll());
        }
        model.addAttribute("pending", requests.pending(all));
        model.addAttribute("registrationEnabled", requests.isEnabled());
        model.addAttribute("publicFormOpen", requests.isPublicFormOpen());
        boolean otpWebhookEnabled = appSettings != null && appSettings.getOtpWebhookSettings().enabled();
        model.addAttribute("otpWebhookEnabled", otpWebhookEnabled);
        model.addAttribute("defaultActivationSmsPreview", requests.defaultActivationSmsPreview());
        return "admin/access";
    }

    /** Accounts for the search field of the dialog, as JSON. */
    @GetMapping("/people")
    @ResponseBody
    public List<Person> people(@RequestParam long chatbotId, @RequestParam(defaultValue = "") String q, Authentication authentication) {
        return allowed(() -> access.findPeople(actor(authentication), chatbotId, q));
    }

    /** Documents of one chatbot for the search field of the dialog, as JSON. */
    @GetMapping("/documents")
    @ResponseBody
    public List<DocumentItem> documents(@RequestParam long chatbotId, @RequestParam(defaultValue = "") String q, Authentication authentication) {
        return allowed(() -> access.findDocuments(actor(authentication), chatbotId, q));
    }

    /** Returns ONLY the categories and documents belonging to {@code chatbotId} for the streamlined access picker UI. */
    @GetMapping("/scope-options")
    @ResponseBody
    public ChatbotAccessService.ScopeOptions scopeOptions(@RequestParam long chatbotId, Authentication authentication) {
        return allowed(() -> access.scopeOptions(actor(authentication), chatbotId));
    }

    @PostMapping("/requests/{id}/approve")
    public String approve(@PathVariable long id, @ModelAttribute DocumentLimit limit,
                          @RequestParam(defaultValue = "") String note,
                          @RequestParam(defaultValue = "false") boolean notifyBySms,
                          @RequestParam(defaultValue = "") String smsMessage,
                          Authentication authentication, RedirectAttributes ra) {
        try {
            String mobile = requests.approveAndResolveMobile(actor(authentication), id, limit, note);
            String baseMsg = "دسترسی فعال شد. شخص بدون حساب قبلی با شماره همراه و کد یک‌بارمصرف وارد می‌شود و حساب موجود با روش همیشگی خود.";
            if (notifyBySms) {
                var smsResult = requests.sendActivationSms(mobile, smsMessage);
                if (smsResult.accepted()) {
                    ra.addFlashAttribute("success", baseMsg + " پیامک اطلاع‌رسانی نیز با موفقیت ارسال شد.");
                } else {
                    ra.addFlashAttribute("success", baseMsg);
                    ra.addFlashAttribute("error", "ارسال پیامک اطلاع‌رسانی به وب‌هوک ناموفق بود: " + smsResult.reason());
                }
            } else {
                ra.addFlashAttribute("success", baseMsg);
            }
        } catch (SecurityException e) {
            throw new AccessDeniedException(e.getMessage(), e);
        } catch (IllegalArgumentException | IllegalStateException e) {
            ra.addFlashAttribute("error", e.getMessage());
        }
        return PAGE + "?view=requests";
    }

    @PostMapping("/requests/{id}/reject")
    public String reject(@PathVariable long id, @RequestParam(defaultValue = "") String note,
                         Authentication authentication, RedirectAttributes ra) {
        return run(ra, "درخواست رد شد.", () -> requests.reject(actor(authentication), id, note));
    }

    @PostMapping("/members/add")
    public String addMember(@RequestParam long chatbotId, @RequestParam String account,
                            @RequestParam(defaultValue = "true") boolean accessEnabled,
                            @ModelAttribute DocumentLimit limit,
                            Authentication authentication, RedirectAttributes ra) {
        return run(ra, "members", accessEnabled ? "دسترسی کاربر ثبت شد." : "دسترسی این کاربر به چت‌بات غیرفعال (مسدود) شد.",
                () -> access.grantByName(actor(authentication), chatbotId, account, limit, accessEnabled));
    }

    @PostMapping("/members/{id}/toggle")
    public String toggleMember(@PathVariable long id, Authentication authentication, RedirectAttributes ra) {
        return run(ra, "members", "وضعیت دسترسی کاربر به این چت‌بات تغییر کرد.",
                () -> access.toggleMemberAccess(actor(authentication), id));
    }

    @PostMapping("/members/{id}/limit")
    public String changeLimit(@PathVariable long id, @ModelAttribute DocumentLimit limit,
                              Authentication authentication, RedirectAttributes ra) {
        return run(ra, "members", "محدودهٔ اسناد تغییر کرد و از سؤال بعدی اعمال می‌شود.",
                () -> access.changeLimit(actor(authentication), id, limit));
    }

    @PostMapping("/members/{id}/remove")
    public String remove(@PathVariable long id, Authentication authentication, RedirectAttributes ra) {
        return run(ra, "members", "دسترسی مستقیم کاربر به چت‌بات برداشته شد.", () -> access.remove(actor(authentication), id));
    }

    @PostMapping("/roles/save")
    public String saveRoleLimit(@RequestParam long chatbotId, @RequestParam long roleId,
                                @ModelAttribute DocumentLimit limit,
                                Authentication authentication, RedirectAttributes ra) {
        return run(ra, "roles", "دسترسی و محدودهٔ اسناد گروه برای این چت‌بات ذخیره شد.",
                () -> access.saveRoleLimit(actor(authentication), chatbotId, roleId, limit));
    }

    @PostMapping("/roles/{id}/delete")
    public String deleteRoleLimit(@PathVariable long id, Authentication authentication, RedirectAttributes ra) {
        return run(ra, "roles", "دسترسی گروهی برداشته شد.", () -> access.deleteRoleLimit(actor(authentication), id));
    }

    @PostMapping("/departments/save")
    public String saveDepartmentAccess(@RequestParam long chatbotId, @RequestParam long departmentId,
                                       @ModelAttribute DocumentLimit limit,
                                       Authentication authentication, RedirectAttributes ra) {
        return run(ra, "departments", "دسترسی و محدودهٔ اسناد واحد سازمانی برای این چت‌بات ذخیره شد.",
                () -> access.saveDepartmentAccess(actor(authentication), chatbotId, departmentId, limit));
    }

    @PostMapping("/departments/delete")
    public String deleteDepartmentAccess(@RequestParam long chatbotId, @RequestParam long departmentId,
                                         Authentication authentication, RedirectAttributes ra) {
        return run(ra, "departments", "دسترسی این واحد سازمانی به چت‌بات برداشته شد.",
                () -> access.deleteDepartmentAccess(actor(authentication), chatbotId, departmentId));
    }

    private static <T> T allowed(Supplier<T> search) {
        try {
            return search.get();
        } catch (SecurityException e) {
            throw new AccessDeniedException(e.getMessage(), e);
        }
    }

    private String run(RedirectAttributes ra, String done, Runnable action) {
        return run(ra, "requests", done, action);
    }

    private String run(RedirectAttributes ra, String view, String done, Runnable action) {
        try {
            action.run();
            ra.addFlashAttribute("success", done);
        } catch (SecurityException e) {
            throw new AccessDeniedException(e.getMessage(), e);
        } catch (IllegalArgumentException | IllegalStateException e) {
            ra.addFlashAttribute("error", e.getMessage());
        }
        return PAGE + "?view=" + view;
    }

    private User actor(Authentication authentication) {
        return users.findByUsername(authentication.getName());
    }
}
