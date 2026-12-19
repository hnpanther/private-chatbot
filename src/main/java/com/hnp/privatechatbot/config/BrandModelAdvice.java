package com.hnp.privatechatbot.config;

import com.hnp.privatechatbot.service.AppSettingService;
import lombok.RequiredArgsConstructor;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ModelAttribute;

/**
 * Puts the administrator-chosen product name and logo flag on every page, including login.
 */
@ControllerAdvice
@RequiredArgsConstructor
public class BrandModelAdvice {

    private final AppSettingService settings;

    @ModelAttribute
    public void brand(Model model) {
        AppSettingService.Brand brand = settings.brand();
        model.addAttribute("brandTitle", brand.title());
        model.addAttribute("brandSubtitle", brand.subtitle());
        model.addAttribute("brandLogo", brand.logo());
    }
}
