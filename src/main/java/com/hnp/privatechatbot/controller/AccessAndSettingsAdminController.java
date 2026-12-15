package com.hnp.privatechatbot.controller;

import com.hnp.privatechatbot.dto.RagCitationDto;
import com.hnp.privatechatbot.entity.AttachmentFormat;
import com.hnp.privatechatbot.entity.ChatMessage;
import com.hnp.privatechatbot.entity.ChatSession;
import com.hnp.privatechatbot.entity.Permission;
import com.hnp.privatechatbot.entity.Role;
import com.hnp.privatechatbot.repository.ChatMessageRepository;
import com.hnp.privatechatbot.repository.ChatSessionRepository;
import com.hnp.privatechatbot.service.AppSettingService;
import com.hnp.privatechatbot.service.RoleService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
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

    // ── Groups / Roles Management (/admin/roles) ──────────────────────────────

    @GetMapping("/roles")
    public String rolesPage(Model model) {
        List<Role> roles = roleService.findAll();
        Map<String, List<Permission>> groupedPermissions = Arrays.stream(Permission.values())
                .collect(Collectors.groupingBy(
                        Permission::getCategoryFa,
                        LinkedHashMap::new,
                        Collectors.toList()
                ));
        model.addAttribute("roles", roles);
        model.addAttribute("groupedPermissions", groupedPermissions);
        model.addAttribute("allPermissions", Permission.values());
        model.addAttribute("attachmentFormats", AttachmentFormat.values());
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
                           RedirectAttributes ra) {
        try {
            roleService.saveRole(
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
            ra.addFlashAttribute("success", "تنظیمات و مجوزهای گروه با موفقیت ذخیره شد.");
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
        return "admin/settings";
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

    // ── Chat Audit & Monitoring (/admin/chats) ────────────────────────────────

    @GetMapping("/chats")
    public String auditChatsPage(@RequestParam(required = false) Long sessionId, Model model, Authentication authentication) {
        List<ChatSession> recentSessions = sessionRepository.findRecentForAudit(PageRequest.of(0, 100));

        ChatSession inspectedSession = null;
        List<ChatMessage> inspectedMessages = Collections.emptyList();
        if (sessionId != null) {
            inspectedSession = sessionRepository.findForAuditById(sessionId).orElse(null);
            if (inspectedSession != null) {
                inspectedMessages = messageRepository.findBySessionOrderByCreatedAtAsc(inspectedSession);
            }
        }

        model.addAttribute("sessions", recentSessions);
        model.addAttribute("inspectedSession", inspectedSession);
        // Audit access alone does not grant the administrator's retrieval diagnostics.
        Map<Long, List<RagCitationDto>> evidence = new LinkedHashMap<>();
        if (authentication != null && authentication.getAuthorities().stream()
                .anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()))) {
            for (ChatMessage message : inspectedMessages) {
                var sources = RagCitationDto.fromJson(message.getRagSources());
                if (!sources.isEmpty()) evidence.put(message.getId(), sources);
            }
        }
        model.addAttribute("auditSources", evidence);
        model.addAttribute("inspectedMessages", inspectedMessages);
        return "admin/chats";
    }
}
