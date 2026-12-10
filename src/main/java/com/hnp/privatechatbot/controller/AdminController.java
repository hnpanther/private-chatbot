package com.hnp.privatechatbot.controller;

import com.hnp.privatechatbot.dto.UserCreateRequest;
import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.entity.Department;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.repository.RoleRepository;
import com.hnp.privatechatbot.security.LoginAttempts;
import com.hnp.privatechatbot.service.AdminService;
import com.hnp.privatechatbot.service.UserService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.validation.BindingResult;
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

    private final AdminService adminService;
    private final UserService userService;
    private final RoleRepository roleRepository;
    private final LoginAttempts loginAttempts;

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
    public String users(Model model) {
        log.debug("GET /admin/users");
        Set<String> lockedUserKeys = loginAttempts.current().stream()
                .filter(e -> loginAttempts.isLocked(e.key()))
                .map(e -> e.key().toLowerCase(Locale.ROOT))
                .collect(Collectors.toSet());
        model.addAttribute("users", userService.findAll());
        model.addAttribute("roles", roleRepository.findAll());
        model.addAttribute("departments", adminService.getAllDepartments());
        model.addAttribute("lockedUserKeys", lockedUserKeys);
        return "admin/users";
    }

    /** Creates a new user account after validating required fields. */
    @PostMapping("/users/create")
    public String createUser(@Valid @ModelAttribute UserCreateRequest req,
                             BindingResult br, RedirectAttributes ra) {
        log.info("POST /admin/users/create: username={}", req.getUsername());
        if (br.hasErrors()) {
            log.debug("Validation errors creating user: {}", br.getAllErrors());
            ra.addFlashAttribute("error", "اطلاعات وارد شده معتبر نیست (نام کاربری، رمز عبور و نام کامل الزامی است)");
            return "redirect:/admin/users";
        }
        try {
            userService.createUser(req);
            ra.addFlashAttribute("success", "کاربر با موفقیت ایجاد شد");
        } catch (Exception e) {
            log.warn("Error creating user: username={}, error={}", req.getUsername(), e.getMessage());
            ra.addFlashAttribute("error", e.getMessage());
        }
        return "redirect:/admin/users";
    }

    /** Updates an existing user's profile, optional password, roles, and departments. */
    @PostMapping("/users/{id}/update")
    public String updateUser(@PathVariable Long id,
                             @ModelAttribute UserCreateRequest req,
                             RedirectAttributes ra) {
        log.info("POST /admin/users/{}/update: fullName={}", id, req.getFullName());
        try {
            userService.updateUser(id, req);
            ra.addFlashAttribute("success", "کاربر با موفقیت ویرایش شد");
        } catch (Exception e) {
            log.warn("Error updating user id={}: {}", id, e.getMessage());
            ra.addFlashAttribute("error", e.getMessage());
        }
        return "redirect:/admin/users";
    }

    /** Flips a user account between enabled and disabled states. */
    @PostMapping("/users/{id}/toggle")
    public String toggleUser(@PathVariable Long id, RedirectAttributes ra) {
        log.info("POST /admin/users/{}/toggle", id);
        try {
            userService.toggleUserEnabled(id);
            ra.addFlashAttribute("success", "وضعیت کاربر با موفقیت تغییر کرد");
        } catch (Exception e) {
            log.warn("Error toggling user id={}: {}", id, e.getMessage());
            ra.addFlashAttribute("error", e.getMessage());
        }
        return "redirect:/admin/users";
    }

    /** Clears an active temporary brute-force sign-in lock for the given username. */
    @PostMapping("/users/unlock")
    public String unlockUser(@RequestParam String username, RedirectAttributes ra) {
        log.info("POST /admin/users/unlock: username={}", username);
        loginAttempts.unlock(username);
        ra.addFlashAttribute("success", "قفل موقت ورود کاربر باز شد");
        return "redirect:/admin/users";
    }

    // ── Departments (ROLE_ADMIN only) ─────────────────────────────────────────

    /** Renders the organizational departments management table. */
    @GetMapping("/departments")
    public String departments(Model model) {
        log.debug("GET /admin/departments");
        model.addAttribute("departments", adminService.getAllDepartments());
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

    // ── ChatBots (ROLE_ADMIN + scoped ROLE_DEPT_ADMIN) ────────────────────────

    /** Renders the chatbots management view scoped to the administrator's permitted departments. */
    @GetMapping("/chatbots")
    public String chatbots(Authentication authentication, Model model) {
        log.debug("GET /admin/chatbots");
        if (isFullAdmin(authentication)) {
            model.addAttribute("chatbots", adminService.getAllChatBots());
            model.addAttribute("departments", adminService.getAllDepartments());
        } else {
            Set<Department> allowedDepts = resolveActorDepartments(authentication);
            model.addAttribute("chatbots", adminService.getChatBotsForDepartments(allowedDepts));
            model.addAttribute("departments", new ArrayList<>(allowedDepts));
        }
        model.addAttribute("newBot", new ChatBot());
        return "admin/chatbots";
    }

    /** Creates or updates a chatbot within the caller's authorized departments and evicts its cached LLM client. */
    @PostMapping("/chatbots/save")
    public String saveChatBot(@ModelAttribute ChatBot chatBot,
                              @RequestParam Long departmentId,
                              Authentication authentication,
                              RedirectAttributes ra) {
        log.info("POST /admin/chatbots/save: id={}, name={}, departmentId={}, provider={}",
                chatBot.getId(), chatBot.getName(), departmentId, chatBot.getLlmProvider());
        try {
            boolean fullAdmin = isFullAdmin(authentication);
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

            chatBot.setDepartment(dept);

            // Retain previously stored API key when editing if the password input was left blank
            if (chatBot.getId() != null
                    && (chatBot.getLlmApiKey() == null || chatBot.getLlmApiKey().isBlank())) {
                adminService.getChatBotById(chatBot.getId())
                        .ifPresent(existing -> chatBot.setLlmApiKey(existing.getLlmApiKey()));
                log.debug("Retaining existing API key for chatbot id={}", chatBot.getId());
            }

            adminService.saveChatBot(chatBot);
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
        if (!isFullAdmin(authentication)) {
            verifyDeptAdminOwnsChatBot(id, resolveActorDepartments(authentication));
        }
        adminService.toggleChatBotActive(id);
        ra.addFlashAttribute("success", "وضعیت فعال‌سازی چت‌بات تغییر کرد");
        return "redirect:/admin/chatbots";
    }

    /** Deletes a chatbot along with its associated chat sessions and messages. */
    @PostMapping("/chatbots/{id}/delete")
    public String deleteChatBot(@PathVariable Long id,
                                Authentication authentication,
                                RedirectAttributes ra) {
        log.info("POST /admin/chatbots/{}/delete", id);
        if (!isFullAdmin(authentication)) {
            verifyDeptAdminOwnsChatBot(id, resolveActorDepartments(authentication));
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
        if (existing.getDepartment() == null || !allowedIds.contains(existing.getDepartment().getId())) {
            throw new AccessDeniedException("شما مجوز مدیریت چت‌بات خارج از واحد سازمانی خود را ندارید");
        }
    }
}
