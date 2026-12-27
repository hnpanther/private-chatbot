package com.hnp.privatechatbot.controller;

import com.hnp.privatechatbot.service.ApiKeyService;
import com.hnp.privatechatbot.dto.PageView;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * Admin MVC controller for issuing, toggling, and permanently revoking external API keys
 * ({@code /admin/api-keys}) used to ingest documents and pre-computed embeddings into {@code pgVector}.
 */
@Controller
@RequestMapping("/admin/api-keys")
@RequiredArgsConstructor
@Slf4j
public class ApiKeyAdminController {

    private final ApiKeyService apiKeyService;

    @org.springframework.beans.factory.annotation.Value("${app.external-rag.enabled:false}")
    private boolean externalRagEnabled;

    @GetMapping
    public String apiKeysPage(@RequestParam(defaultValue = "") String q,
                              @RequestParam(defaultValue = "0") int page,
                              Model model) {
        model.addAttribute("apiKeys", PageView.of(apiKeyService.findAll(), q, page, key -> String.join(" ",
                String.valueOf(key.getTitle()), String.valueOf(key.getDescription()), key.getKeyId(),
                String.valueOf(key.getCreatedBy()))));
        model.addAttribute("externalRagEnabled", externalRagEnabled);
        model.addAttribute("now", LocalDateTime.now());
        return "admin/api-keys";
    }

    @PostMapping("/create")
    public String createApiKey(@RequestParam String title,
                               @RequestParam(required = false) String description,
                               @RequestParam(required = false)
                               @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate expiresOn,
                               Authentication authentication,
                               RedirectAttributes ra) {
        try {
            if (!externalRagEnabled) {
                throw new IllegalStateException("API خارجی روی این سرور خاموش است و کلید جدیدی صادر نمی‌شود.");
            }
            String creator = authentication != null ? authentication.getName() : "admin";
            ApiKeyService.CreatedApiKey created = apiKeyService.create(title, description, expiresOn, creator);
            ra.addFlashAttribute("newlyCreatedToken", created.rawToken());
            ra.addFlashAttribute("newlyCreatedTitle", created.title());
            ra.addFlashAttribute("success", "کلید API جدید با موفقیت صادر شد. مقدار کامل کلید فقط همین یک‌بار نمایش داده می‌شود!");
        } catch (Exception e) {
            log.warn("Failed creating API key: {}", e.getMessage());
            ra.addFlashAttribute("error", e.getMessage());
        }
        return "redirect:/admin/api-keys";
    }

    @PostMapping("/{id}/toggle")
    public String toggleApiKey(@PathVariable Long id, RedirectAttributes ra) {
        try {
            apiKeyService.toggleEnabled(id);
            ra.addFlashAttribute("success", "وضعیت فعال‌سازی کلید API تغییر کرد.");
        } catch (Exception e) {
            ra.addFlashAttribute("error", e.getMessage());
        }
        return "redirect:/admin/api-keys";
    }

    @PostMapping("/{id}/revoke")
    public String revokeApiKey(@PathVariable Long id, RedirectAttributes ra) {
        try {
            apiKeyService.revoke(id);
            ra.addFlashAttribute("success", "کلید API برای همیشه ابطال شد و دیگر قابل استفاده نیست.");
        } catch (Exception e) {
            ra.addFlashAttribute("error", e.getMessage());
        }
        return "redirect:/admin/api-keys";
    }
}
