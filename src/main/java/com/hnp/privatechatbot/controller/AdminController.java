package com.hnp.privatechatbot.controller;

import com.hnp.privatechatbot.dto.UserCreateRequest;
import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.entity.Department;
import com.hnp.privatechatbot.security.LoginAttempts;
import com.hnp.privatechatbot.service.AdminService;
import com.hnp.privatechatbot.service.UserService;
import com.hnp.privatechatbot.repository.RoleRepository;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.validation.BindingResult;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Admin panel controller — all routes require ROLE_ADMIN (enforced in SecurityConfig).
 *
 * Handles CRUD for:
 * - Users           (/admin/users)
 * - Departments     (/admin/departments)
 * - Chatbots        (/admin/chatbots)
 *
 * Dashboard aggregation is at GET /admin.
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

    /** Renders the admin overview dashboard with system-wide entity counters. */
    @GetMapping
    public String dashboard(Model model) {
        log.debug("GET /admin (dashboard)");
        model.addAttribute("stats", adminService.getDashboardStats());
        return "admin/dashboard";
    }

    // ── Users ─────────────────────────────────────────────────────────────────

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

    // ── Departments ───────────────────────────────────────────────────────────

    /** Renders the organizational departments management table. */
    @GetMapping("/departments")
    public String departments(Model model) {
        log.debug("GET /admin/departments");
        model.addAttribute("departments", adminService.getAllDepartments());
        model.addAttribute("newDept", new Department());
        return "admin/departments";
    }

    /** Creates or updates an organizational department. */
    @PostMapping("/departments/save")
    public String saveDepartment(@ModelAttribute Department department, RedirectAttributes ra) {
        log.info("POST /admin/departments/save: id={}, name={}", department.getId(), department.getName());
        try {
            adminService.saveDepartment(department);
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

    // ── ChatBots ──────────────────────────────────────────────────────────────

    /** Renders the chatbots management view along with available departments. */
    @GetMapping("/chatbots")
    public String chatbots(Model model) {
        log.debug("GET /admin/chatbots");
        model.addAttribute("chatbots", adminService.getAllChatBots());
        model.addAttribute("departments", adminService.getAllDepartments());
        model.addAttribute("newBot", new ChatBot());
        return "admin/chatbots";
    }

    /** Creates or updates a chatbot and evicts its cached LLM client instance. */
    @PostMapping("/chatbots/save")
    public String saveChatBot(@ModelAttribute ChatBot chatBot,
                              @RequestParam Long departmentId,
                              RedirectAttributes ra) {
        log.info("POST /admin/chatbots/save: id={}, name={}, departmentId={}, provider={}",
                chatBot.getId(), chatBot.getName(), departmentId, chatBot.getLlmProvider());
        try {
            Department dept = adminService.getAllDepartments().stream()
                    .filter(d -> d.getId().equals(departmentId))
                    .findFirst()
                    .orElseThrow();
            chatBot.setDepartment(dept);

            // When editing: retain the stored API key if the form field was left blank
            // to avoid accidentally clearing a previously configured key.
            if (chatBot.getId() != null
                    && (chatBot.getLlmApiKey() == null || chatBot.getLlmApiKey().isBlank())) {
                adminService.getChatBotById(chatBot.getId())
                        .ifPresent(existing -> chatBot.setLlmApiKey(existing.getLlmApiKey()));
                log.debug("Retaining existing API key for chatbot id={}", chatBot.getId());
            }

            adminService.saveChatBot(chatBot);
            ra.addFlashAttribute("success", "تنظیمات چت‌بات با موفقیت ذخیره شد");
        } catch (Exception e) {
            log.warn("Error saving chatbot name={}: {}", chatBot.getName(), e.getMessage());
            ra.addFlashAttribute("error", e.getMessage());
        }
        return "redirect:/admin/chatbots";
    }

    /** Toggles whether a chatbot is active and visible to users. */
    @PostMapping("/chatbots/{id}/toggle")
    public String toggleChatBot(@PathVariable Long id, RedirectAttributes ra) {
        log.info("POST /admin/chatbots/{}/toggle", id);
        adminService.toggleChatBotActive(id);
        ra.addFlashAttribute("success", "وضعیت فعال‌سازی چت‌بات تغییر کرد");
        return "redirect:/admin/chatbots";
    }

    /** Deletes a chatbot along with its associated chat sessions and messages. */
    @PostMapping("/chatbots/{id}/delete")
    public String deleteChatBot(@PathVariable Long id, RedirectAttributes ra) {
        log.info("POST /admin/chatbots/{}/delete", id);
        try {
            adminService.deleteChatBot(id);
            ra.addFlashAttribute("success", "چت‌بات با موفقیت حذف شد");
        } catch (Exception e) {
            log.warn("Error deleting chatbot id={}: {}", id, e.getMessage());
            ra.addFlashAttribute("error", "حذف چت‌بات انجام نشد: " + e.getMessage());
        }
        return "redirect:/admin/chatbots";
    }
}
