package com.hnp.privatechatbot.controller;

import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.entity.GuardrailRule;
import com.hnp.privatechatbot.repository.RoleRepository;
import com.hnp.privatechatbot.service.AdminService;
import com.hnp.privatechatbot.service.GuardrailService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Admin controller for Phase 15 Policy Guardrails ({@code /admin/guardrails}):
 * rule CRUD, starter presets, live policy simulator, and content-free audit event viewer.
 */
@Controller
@RequestMapping("/admin/guardrails")
@RequiredArgsConstructor
@Slf4j
public class GuardrailAdminController {

    private final GuardrailService guardrailService;
    private final AdminService adminService;
    private final RoleRepository roleRepository;

    @GetMapping
    public String page(Model model) {
        List<ChatBot> bots = adminService.getAllChatBots();
        Map<Long, String> botNames = new LinkedHashMap<>();
        bots.forEach(b -> botNames.put(b.getId(), b.getName()));

        model.addAttribute("rules", guardrailService.listAllRules());
        model.addAttribute("events", guardrailService.recentEvents());
        model.addAttribute("chatbots", bots);
        model.addAttribute("botNames", botNames);
        model.addAttribute("departments", adminService.getAllDepartments());
        model.addAttribute("roles", roleRepository.findAll());
        model.addAttribute("actions", GuardrailRule.Action.values());
        model.addAttribute("modes", GuardrailRule.Mode.values());
        model.addAttribute("targets", GuardrailRule.ScopeTarget.values());
        model.addAttribute("detectors", GuardrailRule.BuiltinDetector.values());
        return "admin/guardrails";
    }

    @PostMapping("/save")
    public String saveRule(@ModelAttribute GuardrailRule rule,
                           Authentication authentication,
                           RedirectAttributes ra) {
        try {
            guardrailService.saveRule(rule, authentication != null ? authentication.getName() : "admin");
            ra.addFlashAttribute("success", "قانون گاردریل با موفقیت ذخیره شد.");
        } catch (Exception e) {
            log.warn("Error saving guardrail rule: {}", e.getMessage());
            ra.addFlashAttribute("error", e.getMessage());
        }
        return "redirect:/admin/guardrails";
    }

    @PostMapping("/{id}/toggle-enabled")
    public String toggleEnabled(@PathVariable Long id, RedirectAttributes ra) {
        try {
            guardrailService.toggleRuleEnabled(id);
            ra.addFlashAttribute("success", "وضعیت فعال‌سازی قانون تغییر کرد.");
        } catch (Exception e) {
            ra.addFlashAttribute("error", e.getMessage());
        }
        return "redirect:/admin/guardrails";
    }

    @PostMapping("/{id}/toggle-mode")
    public String toggleMode(@PathVariable Long id, RedirectAttributes ra) {
        try {
            guardrailService.toggleRuleMode(id);
            ra.addFlashAttribute("success", "حالت اجرای قانون (مشاهده / اعمال فعال) تغییر کرد.");
        } catch (Exception e) {
            ra.addFlashAttribute("error", e.getMessage());
        }
        return "redirect:/admin/guardrails";
    }

    @PostMapping("/{id}/delete")
    public String deleteRule(@PathVariable Long id, RedirectAttributes ra) {
        try {
            guardrailService.deleteRule(id);
            ra.addFlashAttribute("success", "قانون گاردریل حذف شد.");
        } catch (Exception e) {
            ra.addFlashAttribute("error", e.getMessage());
        }
        return "redirect:/admin/guardrails";
    }

    @PostMapping("/presets")
    public String installPresets(Authentication authentication, RedirectAttributes ra) {
        int added = guardrailService.installStarterPresets(authentication != null ? authentication.getName() : "admin");
        ra.addFlashAttribute("success", added > 0
                ? "تعداد " + added + " قانون پیش‌فرض در حالت «مشاهده (آزمایشی)» اضافه شد. پس از بررسی می‌توانید آن‌ها را به حالت اعمال فعال تغییر دهید."
                : "همه قوانین پیش‌فرض قبلاً اضافه شده‌اند.");
        return "redirect:/admin/guardrails";
    }

    /** Dry-run policy simulator returning JSON without recording an audit log entry. */
    @PostMapping("/simulate")
    @ResponseBody
    public Map<String, Object> simulate(@RequestBody Map<String, Object> body) {
        Long chatbotId = parseLong(body.get("chatbotId"));
        Long roleId = parseLong(body.get("roleId"));
        String direction = body.get("direction") != null ? body.get("direction").toString() : "QUESTION";
        String text = body.get("text") != null ? body.get("text").toString() : "";

        Long deptId = null;
        if (chatbotId != null) {
            deptId = adminService.getChatBotById(chatbotId)
                    .map(b -> b.getDepartment() != null ? b.getDepartment().getId() : null)
                    .orElse(null);
        }
        var eval = guardrailService.simulate(chatbotId, deptId, roleId, direction, text);
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("effectiveAction", eval.effectiveAction().name());
        res.put("effectiveActionFa", eval.effectiveAction().getLabelFa());
        res.put("blocked", eval.blocked());
        res.put("redacted", eval.redacted());
        res.put("forceSourceOnly", eval.forceSourceOnly());
        res.put("responseMessage", eval.responseMessage() != null ? eval.responseMessage() : "");
        res.put("transformedText", eval.transformedText() != null ? eval.transformedText() : "");
        res.put("matches", eval.matches().stream().map(m -> Map.of(
                "ruleId", m.ruleId() != null ? m.ruleId() : 0L,
                "ruleName", m.ruleName(),
                "action", m.action().name(),
                "actionFa", m.action().getLabelFa(),
                "mode", m.mode().name(),
                "modeFa", m.mode().getLabelFa(),
                "matchedBy", m.matchedBy()
        )).toList());
        return res;
    }

    private static Long parseLong(Object val) {
        if (val == null) return null;
        String s = val.toString().trim();
        if (s.isEmpty()) return null;
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException ex) {
            return null;
        }
    }
}
