package com.hnp.privatechatbot.controller;

import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.entity.Department;
import com.hnp.privatechatbot.entity.PromptTemplate;
import com.hnp.privatechatbot.service.AdminService;
import com.hnp.privatechatbot.service.PromptTemplateService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Admin controller for managing Phase 12 slash-command prompt templates ({@code /admin/prompts}).
 */
@Controller
@RequestMapping("/admin/prompts")
@RequiredArgsConstructor
public class PromptAdminController {

    private final PromptTemplateService promptService;
    private final AdminService adminService;

    @GetMapping
    public String page(Model model) {
        List<ChatBot> bots = adminService.getAllChatBots();
        List<Department> depts = adminService.getAllDepartments();
        Map<Long, String> botNames = new LinkedHashMap<>();
        bots.forEach(b -> botNames.put(b.getId(), b.getName()));
        Map<Long, String> deptNames = new LinkedHashMap<>();
        depts.forEach(d -> deptNames.put(d.getId(), d.getFullHierarchyName()));

        model.addAttribute("prompts", promptService.listAll());
        model.addAttribute("chatbots", bots);
        model.addAttribute("departments", depts);
        model.addAttribute("botNames", botNames);
        model.addAttribute("deptNames", deptNames);
        return "admin/prompts";
    }

    @PostMapping("/save")
    public String save(@ModelAttribute PromptTemplate prompt,
                       Authentication authentication,
                       RedirectAttributes ra) {
        try {
            promptService.save(prompt, authentication != null ? authentication.getName() : "admin");
            ra.addFlashAttribute("success", "الگوی پرامپت با موفقیت ذخیره شد.");
        } catch (Exception e) {
            ra.addFlashAttribute("error", e.getMessage());
        }
        return "redirect:/admin/prompts";
    }

    @PostMapping("/{id}/toggle")
    public String toggle(@PathVariable Long id, RedirectAttributes ra) {
        try {
            promptService.toggleEnabled(id);
            ra.addFlashAttribute("success", "وضعیت پرامپت تغییر کرد.");
        } catch (Exception e) {
            ra.addFlashAttribute("error", e.getMessage());
        }
        return "redirect:/admin/prompts";
    }

    @PostMapping("/{id}/delete")
    public String delete(@PathVariable Long id, RedirectAttributes ra) {
        try {
            promptService.delete(id);
            ra.addFlashAttribute("success", "الگوی پرامپت حذف شد.");
        } catch (Exception e) {
            ra.addFlashAttribute("error", e.getMessage());
        }
        return "redirect:/admin/prompts";
    }

    @PostMapping("/presets")
    public String installPresets(Authentication authentication, RedirectAttributes ra) {
        int added = promptService.installStarterPrompts(authentication != null ? authentication.getName() : "admin");
        ra.addFlashAttribute("success", added > 0
                ? "تعداد " + added + " الگوی پرامپت پیش‌فرض اضافه شد."
                : "همه الگوهای پیش‌فرض قبلاً ثبت شده‌اند.");
        return "redirect:/admin/prompts";
    }
}
