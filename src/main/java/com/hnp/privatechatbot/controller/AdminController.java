package com.hnp.privatechatbot.controller;

import com.hnp.privatechatbot.dto.PageView;
import com.hnp.privatechatbot.dto.UserCreateRequest;
import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.entity.Department;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.repository.ChatBotRepository;
import com.hnp.privatechatbot.repository.RoleRepository;
import com.hnp.privatechatbot.security.LoginAttempts;
import com.hnp.privatechatbot.service.AdminService;
import com.hnp.privatechatbot.service.PublicChatService;
import com.hnp.privatechatbot.service.UserService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.validation.BindingResult;
import org.springframework.web.bind.WebDataBinder;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Admin panel controller managing system overview, users, departments, and chatbots.
 *
 * <p>Role boundaries (enforced by {@code SecurityConfig} and verified per-department here):
 * <ul>
 *   <li>{@code ROLE_ADMIN} — Unrestricted access to users, departments, chatbots, and documents.</li>
 *   <li>{@code ROLE_DEPT_ADMIN} — Scoped access to the dashboard, chatbots, and RAG documents
 *       belonging strictly to their assigned departments.</li>
 * </ul>
 */
@Controller
@RequestMapping("/admin")
@RequiredArgsConstructor
@Slf4j
public class AdminController {

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ChatBotRepository chatBotRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.hnp.privatechatbot.service.AppSettingService appSettingService;

    private final AdminService adminService;
    private final UserService userService;
    private final RoleRepository roleRepository;
    private final LoginAttempts loginAttempts;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.hnp.privatechatbot.service.ChatbotDelegationService chatbotDelegationService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.hnp.privatechatbot.service.UserExcelImportService userExcelImportService;

    /** Renders the admin overview dashboard with system-wide counters and token usage metrics. */
    @GetMapping
    public String dashboard(Model model) {
        log.debug("GET /admin (dashboard)");
        model.addAttribute("stats", adminService.getDashboardStats());
        return "admin/dashboard";
    }

    // ── Users (ROLE_ADMIN only) ───────────────────────────────────────────────

    /** Renders the user management table along with assignable roles, departments, and active lockouts. */
    @GetMapping("/users")
    public String users(@RequestParam(defaultValue = "") String q,
                        @RequestParam(defaultValue = "") String state,
                        @RequestParam(defaultValue = "0") int page,
                        Model model) {
        log.debug("GET /admin/users");
        Set<String> lockedUserKeys = loginAttempts.current().stream()
                .filter(e -> loginAttempts.isLocked(e.key()))
                .map(e -> e.key().toLowerCase(Locale.ROOT))
                .collect(Collectors.toSet());
        Boolean enabled = switch (state) {
            case "active" -> Boolean.TRUE;
            case "disabled" -> Boolean.FALSE;
            default -> null;
        };
        model.addAttribute("users", userService.search(q, enabled, page));
        model.addAttribute("state", state);
        model.addAttribute("roles", roleRepository.findAll());
        model.addAttribute("departments", adminService.getAllDepartments());
        model.addAttribute("lockedUserKeys", lockedUserKeys);
        return "admin/users";
    }

    /** Creates a new user account after validating required fields. */
    @PostMapping("/users/create")
    public String createUser(@Valid @ModelAttribute UserCreateRequest req,
                             BindingResult br, Authentication authentication, RedirectAttributes ra) {
        log.info("POST /admin/users/create: username={}", req.getUsername());
        if (br.hasErrors()) {
            log.debug("Validation errors creating user: {}", br.getAllErrors());
            ra.addFlashAttribute("error", "اطلاعات وارد شده معتبر نیست (نام کاربری، رمز عبور و نام کامل الزامی است)");
            return "redirect:/admin/users";
        }
        try {
            userService.createUser(req, authentication.getName());
            ra.addFlashAttribute("success", "کاربر با موفقیت ایجاد شد");
        } catch (Exception e) {
            log.warn("Error creating user: username={}, error={}", req.getUsername(), e.getMessage());
            ra.addFlashAttribute("error", e.getMessage());
        }
        return "redirect:/admin/users";
    }

    /** Downloads a sample offline Excel (.xlsx) workbook for bulk user import. */
    @GetMapping("/users/import-template")
    public org.springframework.http.ResponseEntity<byte[]> downloadUserImportTemplate() {
        if (userExcelImportService == null) {
            throw new IllegalStateException("سرویس ورود گروهی اکسل فعال نیست.");
        }
        byte[] bytes = userExcelImportService.buildTemplateWorkbook();
        return org.springframework.http.ResponseEntity.ok()
                .header(org.springframework.http.HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"users-import-template.xlsx\"")
                .contentType(org.springframework.http.MediaType.parseMediaType(
                        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                .body(bytes);
    }

    /** Import form for a group that may import accounts but not open the account list. */
    @GetMapping("/users/import")
    public String userImportPage() {
        return "admin/user-import";
    }

    /** The account list, or the import form when this person may not open the list. */
    private static String afterImport(Authentication authentication) {
        boolean list = authentication.getAuthorities().stream().anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority())
                || "PERM_ADMIN_MANAGE_USERS".equals(a.getAuthority()));
        return list ? "redirect:/admin/users" : "redirect:/admin/users/import";
    }

    /** Bulk-imports user accounts from an uploaded Excel (.xlsx) file. */
    @PostMapping("/users/import")
    public String importUsersFromExcel(@RequestParam("file") org.springframework.web.multipart.MultipartFile file,
                                       Authentication authentication,
                                       RedirectAttributes ra) {
        if (userExcelImportService == null) {
            ra.addFlashAttribute("error", "سرویس ورود گروهی اکسل فعال نیست.");
            return afterImport(authentication);
        }
        try {
            var report = userExcelImportService.importUsers(file, authentication.getName());
            if (report.createdCount() > 0) {
                ra.addFlashAttribute("success",
                        "ورود گروهی انجام شد: " + report.createdCount() + " کاربر از " + report.totalRows() + " ردیف ایجاد شد.");
            } else if (!report.hasErrors()) {
                ra.addFlashAttribute("error", "هیچ ردیف کاربری برای ثبت در فایل یافت نشد.");
            }
            if (report.hasErrors()) {
                String details = report.errors().stream().limit(10).collect(Collectors.joining(" | "));
                if (report.errors().size() > 10) {
                    details += " | ... (" + report.errors().size() + " خطا در کل)";
                }
                ra.addFlashAttribute("error", "ردیف‌های ناموفق: " + details);
            }
        } catch (Exception e) {
            log.warn("Excel import error: {}", e.getMessage());
            ra.addFlashAttribute("error", e.getMessage());
        }
        return afterImport(authentication);
    }

    /** Updates an existing user's profile, optional password, roles, and departments. */
    @PostMapping("/users/{id}/update")
    public String updateUser(@PathVariable Long id,
                             @ModelAttribute UserCreateRequest req,
                             Authentication authentication, RedirectAttributes ra) {
        log.info("POST /admin/users/{}/update: fullName={}", id, req.getFullName());
        try {
            userService.updateUser(id, req, authentication.getName());
            ra.addFlashAttribute("success", "کاربر با موفقیت ویرایش شد");
        } catch (Exception e) {
            log.warn("Error updating user id={}: {}", id, e.getMessage());
            ra.addFlashAttribute("error", e.getMessage());
        }
        return "redirect:/admin/users";
    }

    /** Flips a user account between enabled and disabled states. */
    @PostMapping("/users/{id}/toggle")
    public String toggleUser(@PathVariable Long id, Authentication authentication, RedirectAttributes ra) {
        log.info("POST /admin/users/{}/toggle", id);
        try {
            userService.toggleUserEnabled(id, authentication.getName());
            ra.addFlashAttribute("success", "وضعیت کاربر با موفقیت تغییر کرد");
        } catch (Exception e) {
            log.warn("Error toggling user id={}: {}", id, e.getMessage());
            ra.addFlashAttribute("error", e.getMessage());
        }
        return "redirect:/admin/users";
    }

    /** Deletes an account that has no related data. */
    @PostMapping("/users/{id}/delete")
    public String deleteUser(@PathVariable Long id, Authentication authentication, RedirectAttributes ra) {
        log.info("POST /admin/users/{}/delete", id);
        try {
            userService.deleteUser(id, authentication.getName());
            ra.addFlashAttribute("success", "کاربر حذف شد");
        } catch (Exception e) {
            log.warn("User id={} was not deleted: {}", id, e.getMessage());
            ra.addFlashAttribute("error", e.getMessage());
        }
        return "redirect:/admin/users";
    }

    /** Clears an active temporary brute-force sign-in lock for the given username after verifying actor authority. */
    @PostMapping("/users/unlock")
    public String unlockUser(@RequestParam String username, Authentication authentication, RedirectAttributes ra) {
        log.info("POST /admin/users/unlock: username={}, actor={}", username,
                authentication != null ? authentication.getName() : "unknown");
        try {
            if (authentication != null && authentication.getName() != null) {
                userService.requireMayManageUsername(username, authentication.getName());
            }
            loginAttempts.unlock(username);
            ra.addFlashAttribute("success", "قفل موقت ورود کاربر باز شد");
        } catch (Exception e) {
            log.warn("Unlock refused for username={}: {}", username, e.getMessage());
            ra.addFlashAttribute("error", e.getMessage());
        }
        return "redirect:/admin/users";
    }

    // ── Departments (ROLE_ADMIN only) ─────────────────────────────────────────

    /** Renders the organizational departments management table. */
    @GetMapping("/departments")
    public String departments(@RequestParam(defaultValue = "") String q,
                              @RequestParam(defaultValue = "0") int page,
                              Model model) {
        log.debug("GET /admin/departments");
        List<Department> all = adminService.getAllDepartments();
        // The dialog needs every department as a possible parent, so only the table is paged.
        model.addAttribute("departments", all);
        model.addAttribute("list", PageView.of(all, q, page, d -> d.getFullHierarchyName() + " " + d.getNameEn()
                + " " + d.getDescription()));
        model.addAttribute("newDept", new Department());
        return "admin/departments";
    }

    /** Creates or updates an organizational department with an optional parent department. */
    @PostMapping("/departments/save")
    public String saveDepartment(@ModelAttribute Department department,
                                 @RequestParam(required = false) Long parentId,
                                 RedirectAttributes ra) {
        log.info("POST /admin/departments/save: id={}, name={}, parentId={}",
                department.getId(), department.getName(), parentId);
        try {
            if (parentId == null) {
                department.setParent(null);
                adminService.saveDepartment(department);
            } else {
                adminService.saveDepartment(department, parentId);
            }
            ra.addFlashAttribute("success", "اطلاعات واحد سازمانی با موفقیت ذخیره شد");
        } catch (Exception e) {
            log.warn("Error saving department name={}: {}", department.getName(), e.getMessage());
            ra.addFlashAttribute("error", e.getMessage());
        }
        return "redirect:/admin/departments";
    }

    /** Deletes a department by ID. */
    @PostMapping("/departments/{id}/delete")
    public String deleteDepartment(@PathVariable Long id, RedirectAttributes ra) {
        log.info("POST /admin/departments/{}/delete", id);
        try {
            adminService.deleteDepartment(id);
            ra.addFlashAttribute("success", "واحد سازمانی با موفقیت حذف شد");
        } catch (Exception e) {
            log.warn("Error deleting department id={}: {}", id, e.getMessage());
            ra.addFlashAttribute("error", "حذف واحد انجام نشد: " + e.getMessage());
        }
        return "redirect:/admin/departments";
    }

    /** Absent in tests that build this controller by hand. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.hnp.privatechatbot.service.ChatbotAccessService accessService;

    @org.springframework.beans.factory.annotation.Value("${app.registration.enabled:false}")
    private boolean registrationEnabled;

    /** These values come from their own parameters. A form must not write into related records. */
    @InitBinder({"chatBot", "department"})
    void bindOnlyOwnFields(WebDataBinder binder) {
        binder.setDisallowedFields("createdAt", "department", "department.*", "parent", "parent.*", "chatBots", "chatBots*",
                "extraDepartments", "extraDepartments*", "managers", "managers*");
    }

    // ── ChatBots (ROLE_ADMIN + scoped ROLE_DEPT_ADMIN) ────────────────────────

    /** Renders the chatbots management view scoped to the administrator's permitted departments. */
    @GetMapping("/chatbots")
    public String chatbots(@RequestParam(defaultValue = "") String q,
                           @RequestParam(defaultValue = "0") int page,
                           Authentication authentication, Model model) {
        log.debug("GET /admin/chatbots");
        boolean fullAdmin = isFullAdmin(authentication);
        boolean deptBotAdmin = hasDeptBotManageAuthority(authentication);
        // Department managers may open this page and toggle a chatbot. Create, edit and delete stay with the full admin.
        boolean canCreateOrDelete = fullAdmin;

        List<ChatBot> visibleBots;
        List<Department> visibleDepts;
        Set<Long> restrictedSettingsBotIds = new java.util.HashSet<>();

        if (fullAdmin) {
            visibleBots = adminService.getAllChatBots();
            visibleDepts = adminService.getAllDepartments();
        } else {
            java.util.Map<Long, ChatBot> botMap = new java.util.LinkedHashMap<>();
            java.util.Map<Long, Department> deptMap = new java.util.LinkedHashMap<>();
            Set<Long> fullDeptBotIds = new java.util.HashSet<>();

            if (deptBotAdmin) {
                Set<Department> allowedDepts = resolveActorDepartments(authentication);
                for (Department d : allowedDepts) deptMap.put(d.getId(), d);
                // Only chatbots owned by the manager's department tree are manageable;
                // further-department links (chatbot_departments) grant chat use only, never management.
                for (ChatBot b : adminService.getChatBotsForDepartments(allowedDepts)) {
                    botMap.put(b.getId(), b);
                    fullDeptBotIds.add(b.getId());
                }
            }
            if (chatbotDelegationService != null && authentication != null && authentication.getName() != null) {
                User actor = userService.findByUsername(authentication.getName());
                for (ChatBot b : chatbotDelegationService.settingsEditableChatbots(actor)) {
                    botMap.putIfAbsent(b.getId(), b);
                    if (b.getDepartment() != null) {
                        deptMap.putIfAbsent(b.getDepartment().getId(), b.getDepartment());
                    }
                    if (!fullDeptBotIds.contains(b.getId())) {
                        restrictedSettingsBotIds.add(b.getId());
                    }
                }
            }
            visibleBots = new ArrayList<>(botMap.values());
            visibleDepts = new ArrayList<>(deptMap.values());
        }

        model.addAttribute("chatbots", PageView.of(visibleBots, q, page, b -> String.join(" ",
                String.valueOf(b.getName()), String.valueOf(b.getDescription()), String.valueOf(b.getLlmModel()),
                String.valueOf(b.getLlmProvider()), String.valueOf(b.getRagFilterKey()),
                b.getDepartment() == null ? "" : b.getDepartment().getFullHierarchyName())));
        model.addAttribute("departments", visibleDepts);
        model.addAttribute("canCreateOrDeleteBots", canCreateOrDelete);
        model.addAttribute("publicChatFeatureAllowed",
                appSettingService != null && appSettingService.isPublicChatFeatureAllowed());
        model.addAttribute("canEditChatBots", fullAdmin);
        if (fullAdmin && accessService != null) {
            model.addAttribute("botDepartments", accessService.departmentsByChatbot());
            model.addAttribute("botManagers", accessService.managersByChatbot());
            model.addAttribute("botManagerItems", serializeManagerSummaries(accessService.managerSummariesByChatbot()));
            model.addAttribute("registrationEnabled", registrationEnabled);
        }
        model.addAttribute("restrictedSettingsBotIds", restrictedSettingsBotIds);
        model.addAttribute("newBot", new ChatBot());
        return "admin/chatbots";
    }

    /** JSON search endpoint for selecting chatbot managers from the active user list (full administrator only). */
    @GetMapping("/chatbots/manager-candidates")
    @ResponseBody
    public List<com.hnp.privatechatbot.repository.ChatbotAccessRepository.ManagerCandidate> managerCandidates(
            @RequestParam(defaultValue = "") String q,
            Authentication authentication) {
        if (!isFullAdmin(authentication) || accessService == null) {
            throw new AccessDeniedException("فقط مدیر کل می‌تواند مدیران چت‌بات را انتخاب کند.");
        }
        User actor = userService.findByUsername(authentication.getName());
        try {
            return accessService.findManagerCandidates(actor, q);
        } catch (SecurityException e) {
            throw new AccessDeniedException(e.getMessage(), e);
        }
    }

    /** Encodes each chatbot's manager list as JSON for safe {@code th:data-manageritems} attribute binding. */
    private static java.util.Map<Long, String> serializeManagerSummaries(
            java.util.Map<Long, List<com.hnp.privatechatbot.repository.ChatbotAccessRepository.ManagerCandidate>> summaries) {
        java.util.Map<Long, String> encoded = new java.util.LinkedHashMap<>();
        if (summaries == null || summaries.isEmpty()) {
            return encoded;
        }
        com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        for (var entry : summaries.entrySet()) {
            try {
                List<java.util.Map<String, String>> compact = entry.getValue().stream()
                        .map(m -> java.util.Map.of(
                                "username", m.username() != null ? m.username() : "",
                                "fullName", m.fullName() != null ? m.fullName() : ""))
                        .toList();
                encoded.put(entry.getKey(), mapper.writeValueAsString(compact));
            } catch (Exception ignored) {
                encoded.put(entry.getKey(), "[]");
            }
        }
        return encoded;
    }

    /** Creates or updates a chatbot. Only a full admin may change structure. A delegated grant may save operational fields. */
    @PostMapping("/chatbots/save")
    public String saveChatBot(@ModelAttribute ChatBot chatBot,
                              @RequestParam(required = false) Long departmentId,
                              @RequestParam(defaultValue = "false") boolean withAccess,
                              @RequestParam(defaultValue = "") List<Long> furtherDepartmentIds,
                              @RequestParam(defaultValue = "") String managerNames,
                              Authentication authentication,
                              RedirectAttributes ra) {
        log.info("POST /admin/chatbots/save: id={}, name={}, departmentId={}, provider={}",
                chatBot.getId(), chatBot.getName(), departmentId, chatBot.getLlmProvider());
        try {
            boolean fullAdmin = isFullAdmin(authentication);
            boolean deptBotAdmin = hasDeptBotManageAuthority(authentication);

            // Check whether this edit is covered by a delegated per-chatbot operational settings grant
            if (!fullAdmin && chatBot.getId() != null && isDelegatedOnlySettingsEdit(chatBot.getId(), authentication, deptBotAdmin)) {
                ChatBot existing = adminService.getChatBotById(chatBot.getId())
                        .orElseThrow(() -> new IllegalArgumentException("ChatBot not found: " + chatBot.getId()));
                // Apply ONLY safe operational settings; keep name, department, ragFilterKey, and LLM infra locked
                existing.setDescription(chatBot.getDescription());
                existing.setSystemPrompt(chatBot.getSystemPrompt());
                if (chatBot.getIcon() != null && !chatBot.getIcon().isBlank()) {
                    existing.setIcon(chatBot.getIcon());
                }
                existing.setRagEnabled(chatBot.isRagEnabled());
                existing.setThinkingEnabled(chatBot.isThinkingEnabled());
                existing.setChartsEnabled(chatBot.isChartsEnabled());
                existing.setTablesEnabled(chatBot.isTablesEnabled());
                existing.setDiagramsEnabled(chatBot.isDiagramsEnabled());
                existing.setActive(chatBot.isActive());

                adminService.saveChatBot(existing);
                ra.addFlashAttribute("success", "تنظیمات عملیاتی چت‌بات با موفقیت ذخیره شد");
                return "redirect:/admin/chatbots";
            }

            if (!fullAdmin) {
                throw new AccessDeniedException("مدیر واحد فقط می‌تواند چت‌بات را فعال یا غیرفعال کند");
            }
            if (departmentId == null) {
                throw new IllegalArgumentException("انتخاب واحد سازمانی الزامی است");
            }

            List<Department> candidateDepts = fullAdmin
                    ? adminService.getAllDepartments()
                    : new ArrayList<>(resolveActorDepartments(authentication));

            Department dept = candidateDepts.stream()
                    .filter(d -> d.getId().equals(departmentId))
                    .findFirst()
                    .orElseThrow(() -> new AccessDeniedException("شما مجوز مدیریت این واحد سازمانی را ندارید"));

            if (!fullAdmin && chatBot.getId() != null) {
                verifyDeptAdminOwnsChatBot(chatBot.getId(), candidateDepts);
            }

            validateLlmTuningParameters(chatBot);
            validateAndNormalizePublicSettings(chatBot);
            if (chatBot.getRegistrationDisplayTitle() != null) {
                String trimmed = chatBot.getRegistrationDisplayTitle().trim();
                chatBot.setRegistrationDisplayTitle(trimmed.isEmpty() ? null
                        : trimmed.substring(0, Math.min(150, trimmed.length())));
            }
            chatBot.setDepartment(dept);

            // Retain previously stored API key ONLY when the destination endpoint and provider are unchanged (A10).
            if (chatBot.getId() != null
                    && (chatBot.getLlmApiKey() == null || chatBot.getLlmApiKey().isBlank())) {
                adminService.getChatBotById(chatBot.getId()).ifPresent(existing -> {
                    boolean sameProvider = existing.getLlmProvider() == chatBot.getLlmProvider();
                    boolean sameEndpoint = normalizedEndpoint(existing.getLlmBaseUrl())
                            .equals(normalizedEndpoint(chatBot.getLlmBaseUrl()));
                    if (sameProvider && sameEndpoint) {
                        chatBot.setLlmApiKey(existing.getLlmApiKey());
                        log.debug("Retaining existing API key for chatbot id={}", chatBot.getId());
                    } else {
                        chatBot.setLlmApiKey(null);
                        log.info("Cleared stored API key for chatbot id={} because model provider or baseUrl changed (A10)",
                                chatBot.getId());
                    }
                });
            }

            if (withAccess && accessService != null) {
                adminService.saveChatBotWithAccess(
                        chatBot, true, furtherDepartmentIds, List.of(managerNames.split("[\\r\\n,،;]+")));
            } else {
                adminService.saveChatBot(chatBot);
            }
            ra.addFlashAttribute("success", "تنظیمات چت‌بات با موفقیت ذخیره شد");
        } catch (AccessDeniedException e) {
            throw e;
        } catch (Exception e) {
            log.warn("Error saving chatbot name={}: {}", chatBot.getName(), e.getMessage());
            ra.addFlashAttribute("error", e.getMessage());
        }
        return "redirect:/admin/chatbots";
    }

    /** Toggles whether a chatbot is active and visible to users. */
    @PostMapping("/chatbots/{id}/toggle")
    public String toggleChatBot(@PathVariable Long id,
                                Authentication authentication,
                                RedirectAttributes ra) {
        log.info("POST /admin/chatbots/{}/toggle", id);
        boolean fullAdmin = isFullAdmin(authentication);
        if (!fullAdmin) {
            boolean deptBotAdmin = hasDeptBotManageAuthority(authentication);
            if (!isDelegatedOnlySettingsEdit(id, authentication, deptBotAdmin)) {
                if (!deptBotAdmin) {
                    throw new AccessDeniedException("شما مجوز تغییر وضعیت این چت‌بات را ندارید");
                }
                verifyDeptAdminOwnsChatBot(id, resolveActorDepartments(authentication));
            }
        }
        adminService.toggleChatBotActive(id);
        ra.addFlashAttribute("success", "وضعیت فعال‌سازی چت‌بات تغییر کرد");
        return "redirect:/admin/chatbots";
    }

    /** Deletes a chatbot that has no conversations or other related data. */
    @PostMapping("/chatbots/{id}/delete")
    public String deleteChatBot(@PathVariable Long id,
                                Authentication authentication,
                                RedirectAttributes ra) {
        log.info("POST /admin/chatbots/{}/delete", id);
        if (!isFullAdmin(authentication)) {
            throw new AccessDeniedException("حذف چت‌بات فقط برای مدیر کل مجاز است");
        }
        try {
            adminService.deleteChatBot(id);
            ra.addFlashAttribute("success", "چت‌بات با موفقیت حذف شد");
        } catch (Exception e) {
            log.warn("Error deleting chatbot id={}: {}", id, e.getMessage());
            ra.addFlashAttribute("error", "حذف چت‌بات انجام نشد: " + e.getMessage());
        }
        return "redirect:/admin/chatbots";
    }

    // ── Authorization Helpers ─────────────────────────────────────────────────

    private boolean isFullAdmin(Authentication auth) {
        return auth != null && auth.getAuthorities().stream()
                .anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority())
                        || "PERM_ADMIN_ALL_DEPARTMENTS".equals(a.getAuthority()));
    }

    private boolean hasDeptBotManageAuthority(Authentication auth) {
        return auth != null && auth.getAuthorities().stream()
                .anyMatch(a -> "ROLE_DEPT_ADMIN".equals(a.getAuthority())
                        || "PERM_DEPT_MANAGE_CHATBOTS".equals(a.getAuthority()));
    }

    private boolean isDelegatedOnlySettingsEdit(Long chatbotId, Authentication auth, boolean deptBotAdmin) {
        if (chatbotId == null || chatbotDelegationService == null || auth == null || auth.getName() == null) {
            return false;
        }
        if (deptBotAdmin) {
            Set<Long> deptIds = resolveActorDepartments(auth).stream().map(Department::getId).collect(Collectors.toSet());
            java.util.Optional<ChatBot> opt = adminService.getChatBotById(chatbotId);
            if (opt.isPresent() && opt.get().getDepartment() != null && deptIds.contains(opt.get().getDepartment().getId())) {
                return false; // Covered by full department admin privilege
            }
        }
        User actor = userService.findByUsername(auth.getName());
        return actor != null && chatbotDelegationService.settingsEditableChatbotIds(actor).contains(chatbotId);
    }

    private Set<Department> resolveActorDepartments(Authentication auth) {
        if (auth == null || auth.getName() == null) {
            return Collections.emptySet();
        }
        User actor = userService.findByUsername(auth.getName());
        if (actor == null || actor.getDepartments() == null || actor.getDepartments().isEmpty()) {
            return Collections.emptySet();
        }
        Set<Department> expanded = adminService.expandDepartmentsWithDescendants(actor.getDepartments());
        return expanded != null && !expanded.isEmpty() ? expanded : actor.getDepartments();
    }

    private void verifyDeptAdminOwnsChatBot(Long chatbotId, java.util.Collection<Department> allowedDepts) {
        Set<Long> allowedIds = allowedDepts.stream().map(Department::getId).collect(Collectors.toSet());
        ChatBot existing = adminService.getChatBotById(chatbotId)
                .orElseThrow(() -> new IllegalArgumentException("ChatBot not found: " + chatbotId));
        // Further-department links (chatbot_departments) grant chat use only, never management.
        boolean ownsPrimary = existing.getDepartment() != null && allowedIds.contains(existing.getDepartment().getId());
        if (!ownsPrimary) {
            throw new AccessDeniedException("شما مجوز مدیریت چت‌بات خارج از واحد سازمانی خود را ندارید");
        }
    }

    /** Validates and normalizes isolated public chatbot settings (full admins only). */
    private void validateAndNormalizePublicSettings(ChatBot chatBot) {
        boolean featureAllowed = appSettingService != null && appSettingService.isPublicChatFeatureAllowed();
        if (!featureAllowed) {
            if (chatBot.isPublicAccess()) {
                throw new IllegalArgumentException(
                        "قابلیت چت‌بات عمومی در تنظیمات سرور (app.public-chat.enabled) غیرفعال است و نمی‌توان آن را فعال کرد");
            }
            // Preserve existing slug/settings untouched when editing unrelated fields while feature is off
            if (chatBot.getId() != null) {
                adminService.getChatBotById(chatBot.getId()).ifPresent(existing -> {
                    chatBot.setPublicAccess(false);
                    chatBot.setPublicSlug(existing.getPublicSlug());
                    chatBot.setPublicShowSources(existing.isPublicShowSources());
                    chatBot.setPublicSessionTokenLimit(existing.getPublicSessionTokenLimit());
                    chatBot.setPublicDailyTokenLimit(existing.getPublicDailyTokenLimit());
                    chatBot.setPublicMaxMessageChars(existing.getPublicMaxMessageChars());
                });
            } else {
                chatBot.setPublicAccess(false);
                chatBot.setPublicSlug(null);
                chatBot.setPublicShowSources(false);
                chatBot.setPublicSessionTokenLimit(null);
                chatBot.setPublicDailyTokenLimit(null);
                chatBot.setPublicMaxMessageChars(null);
            }
            return;
        }
        String normalizedSlug = PublicChatService.normalizeSlug(chatBot.getPublicSlug());
        if (chatBot.isPublicAccess() && normalizedSlug == null) {
            throw new IllegalArgumentException("برای انتشار عمومی چت‌بات، وارد کردن شناسه آدرس عمومی (Slug) الزامی است");
        }
        if (normalizedSlug != null && chatBotRepository != null) {
            chatBotRepository.findByPublicSlugIgnoreCase(normalizedSlug).ifPresent(other -> {
                if (chatBot.getId() == null || !other.getId().equals(chatBot.getId())) {
                    throw new IllegalArgumentException("این شناسه آدرس عمومی قبلاً برای چت‌بات دیگری ثبت شده است: " + normalizedSlug);
                }
            });
        }
        chatBot.setPublicSlug(normalizedSlug);
        if (chatBot.getPublicSessionTokenLimit() != null && chatBot.getPublicSessionTokenLimit() <= 0) {
            chatBot.setPublicSessionTokenLimit(null);
        }
        if (chatBot.getPublicDailyTokenLimit() != null && chatBot.getPublicDailyTokenLimit() <= 0) {
            chatBot.setPublicDailyTokenLimit(null);
        }
        if (chatBot.getPublicMaxMessageChars() != null) {
            if (chatBot.getPublicMaxMessageChars() <= 0) {
                chatBot.setPublicMaxMessageChars(null);
            } else if (chatBot.getPublicMaxMessageChars() < 100 || chatBot.getPublicMaxMessageChars() > 20_000) {
                throw new IllegalArgumentException("حداکثر طول پیام چت‌بات عمومی باید بین ۱۰۰ تا ۲۰۰۰۰ کاراکتر باشد");
            }
        }
    }

    /** Validates optional per-chatbot LLM sampling parameters before saving. */
    private static void validateLlmTuningParameters(ChatBot chatBot) {
        if (chatBot.getLlmMaxTokens() != null && chatBot.getLlmMaxTokens() <= 0) {
            chatBot.setLlmMaxTokens(null);
        }
        // PromptBudget needs at least 8000 tokens for instructions, evidence and an answer.
        if (chatBot.getLlmContextTokens() != null
                && (chatBot.getLlmContextTokens() < 8_000 || chatBot.getLlmContextTokens() > 2_000_000)) {
            throw new IllegalArgumentException("پنجرهٔ متن مدل باید بین ۸۰۰۰ تا ۲۰۰۰۰۰۰ توکن باشد");
        }
        if (chatBot.getLlmTemperature() != null
                && (!Double.isFinite(chatBot.getLlmTemperature())
                    || chatBot.getLlmTemperature() < 0.0 || chatBot.getLlmTemperature() > 2.0)) {
            throw new IllegalArgumentException("مقدار Temperature باید بین 0 تا 2 باشد");
        }
        if (chatBot.getLlmTopP() != null
                && (!Double.isFinite(chatBot.getLlmTopP())
                    || chatBot.getLlmTopP() < 0.0 || chatBot.getLlmTopP() > 1.0)) {
            throw new IllegalArgumentException("مقدار Top-P باید بین 0 تا 1 باشد");
        }
        if (chatBot.getLlmFrequencyPenalty() != null
                && (!Double.isFinite(chatBot.getLlmFrequencyPenalty())
                    || chatBot.getLlmFrequencyPenalty() < -2.0 || chatBot.getLlmFrequencyPenalty() > 2.0)) {
            throw new IllegalArgumentException("مقدار Frequency Penalty باید بین -2 تا 2 باشد");
        }
        if (chatBot.getLlmPresencePenalty() != null
                && (!Double.isFinite(chatBot.getLlmPresencePenalty())
                    || chatBot.getLlmPresencePenalty() < -2.0 || chatBot.getLlmPresencePenalty() > 2.0)) {
            throw new IllegalArgumentException("مقدار Presence Penalty باید بین -2 تا 2 باشد");
        }
    }

    /** Normalizes a model endpoint URL for destination-change comparison when preserving API keys (A10). */
    private static String normalizedEndpoint(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return "";
        }
        String trimmed = rawUrl.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed.toLowerCase(java.util.Locale.ROOT);
    }
}
