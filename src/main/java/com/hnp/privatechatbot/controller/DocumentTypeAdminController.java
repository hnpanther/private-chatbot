package com.hnp.privatechatbot.controller;

import com.hnp.privatechatbot.service.DocumentTypeService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/** Document types of the catalog. Like the catalog itself, only {@code ROLE_ADMIN} may change them. */
@Controller
@RequestMapping("/admin/documents/types")
@RequiredArgsConstructor
public class DocumentTypeAdminController {

    private final DocumentTypeService types;

    @GetMapping
    public String list(Model model) {
        model.addAttribute("types", types.findAll());
        return "admin/document-types";
    }

    /** Adds a type, or renames the one with the given code. */
    @PostMapping("/save")
    public String save(@RequestParam(defaultValue = "") String code, @RequestParam String name, RedirectAttributes redirect) {
        return run(redirect, "نوع سند ذخیره شد.", () -> types.save(code, name));
    }

    @PostMapping("/{code}/delete")
    public String delete(@PathVariable String code, RedirectAttributes redirect) {
        return run(redirect, "نوع سند حذف شد.", () -> types.delete(code));
    }

    private static String run(RedirectAttributes redirect, String success, Runnable action) {
        try {
            action.run();
            redirect.addFlashAttribute("success", success);
        } catch (IllegalArgumentException | IllegalStateException ex) {
            redirect.addFlashAttribute("error", ex.getMessage());
        }
        return "redirect:/admin/documents/types";
    }
}
