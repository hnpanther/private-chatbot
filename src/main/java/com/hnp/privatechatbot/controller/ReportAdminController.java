package com.hnp.privatechatbot.controller;

import com.hnp.privatechatbot.dto.PageView;
import com.hnp.privatechatbot.report.ReportAdminService;
import com.hnp.privatechatbot.report.ReportAnswerService;
import com.hnp.privatechatbot.report.ReportAdminService.Draft;
import com.hnp.privatechatbot.report.ReportDatabase;
import com.hnp.privatechatbot.report.ReportParameter;
import com.hnp.privatechatbot.report.ReportResult;
import com.hnp.privatechatbot.report.ReportSql;
import com.hnp.privatechatbot.report.ReportUnavailableException;
import com.hnp.privatechatbot.service.AdminService;
import com.hnp.privatechatbot.service.UserService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * Approved reports on the external read-only database. A report contains SQL text, so the pages are limited to
 * {@code ROLE_ADMIN} in {@code SecurityConfig} and cannot be delegated with a permission.
 */
@Controller
@RequestMapping("/admin/reports")
@RequiredArgsConstructor
public class ReportAdminController {

    /** Prefix of trial values in the edit form, so they cannot collide with the fields of the definition. */
    private static final String TRIAL_PREFIX = "trial.";

    private final ReportAdminService reports;
    private final ReportDatabase database;
    private final AdminService adminService;
    private final UserService userService;

    /** Report list with the connection state. */
    @GetMapping
    public String list(@RequestParam(defaultValue = "") String q, @RequestParam(defaultValue = "0") int page, Model model) {
        model.addAttribute("reports", PageView.of(reports.list(), q, page,
                row -> row.report().getTitle() + " " + row.report().getDescription() + " "
                        + row.report().getChatBots().stream().map(b -> b.getName()).toList() + " "
                        + row.report().getDepartments().stream().map(d -> d.getName()).toList()));
        model.addAttribute("databaseEnabled", database.isEnabled());
        model.addAttribute("databaseType", database.type());
        return "admin/reports";
    }

    /** Opens a connection on request, because an unreachable server would otherwise delay the list. */
    @PostMapping("/check")
    @ResponseBody
    public Map<String, Object> check() {
        try {
            return Map.of("ok", true, "message", "اتصال برقرار است: " + database.describe());
        } catch (ReportUnavailableException ex) {
            return Map.of("ok", false, "message", "اتصال برقرار نشد: " + ex.getMessage());
        }
    }

    @GetMapping("/new")
    public String create(Model model) {
        return form(Draft.blank(), model);
    }

    @GetMapping("/{id}")
    public String edit(@PathVariable Long id, Model model, RedirectAttributes ra) {
        try {
            return form(reports.draft(id), model);
        } catch (IllegalArgumentException ex) {
            ra.addFlashAttribute("error", ex.getMessage());
            return "redirect:/admin/reports";
        }
    }

    /** A rejected definition is shown again with everything the administrator typed. */
    @PostMapping("/save")
    public String save(@RequestParam(required = false) Long id,
                       @RequestParam(defaultValue = "") String title,
                       @RequestParam(defaultValue = "") String description,
                       @RequestParam(defaultValue = "") String sqlText,
                       @RequestParam(defaultValue = "[]") String parameters,
                       @RequestParam(required = false) Integer maxRows,
                       @RequestParam(defaultValue = "") String totalColumns,
                       @RequestParam(defaultValue = "false") boolean enabled,
                       @RequestParam(required = false) Set<Long> chatbotIds,
                       @RequestParam(required = false) Set<Long> departmentIds,
                       @AuthenticationPrincipal UserDetails principal,
                       Model model, RedirectAttributes ra) {
        Draft draft = draft(id, title, description, sqlText, parameters, maxRows, totalColumns, enabled, chatbotIds, departmentIds);
        try {
            reports.save(draft, principal.getUsername());
            ra.addFlashAttribute("success", "گزارش «" + title.strip() + "» ذخیره شد.");
            return "redirect:/admin/reports";
        } catch (IllegalArgumentException ex) {
            model.addAttribute("error", ex.getMessage());
            return form(draft, model);
        }
    }

    /** Runs the definition in the form without saving it. */
    @PostMapping("/trial")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> trial(@RequestParam(required = false) Long id,
                                                     @RequestParam(defaultValue = "") String title,
                                                     @RequestParam(defaultValue = "") String sqlText,
                                                     @RequestParam(defaultValue = "[]") String parameters,
                                                     @RequestParam(required = false) Integer maxRows,
                       @RequestParam(defaultValue = "") String totalColumns,
                                                     @RequestParam(required = false) Long trialDepartmentId,
                                                     @RequestParam Map<String, String> form,
                                                     @AuthenticationPrincipal UserDetails principal) {
        Map<String, String> values = new HashMap<>();
        form.forEach((name, value) -> {
            if (name.startsWith(TRIAL_PREFIX)) values.put(name.substring(TRIAL_PREFIX.length()), value);
        });
        try {
            ReportResult result = reports.trial(
                    draft(id, title, "", sqlText, parameters, maxRows, totalColumns, false, null, null), values, trialDepartmentId,
                    userService.findByUsername(principal.getUsername()));
            Map<String, Object> reply = new HashMap<>(Map.of("columns", result.columns(), "rows", result.rows(),
                    "truncated", result.truncated()));
            if (result.summary() != null) reply.put("summary", result.summary());
            return ResponseEntity.ok(reply);
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(Map.of("errorMessage", ex.getMessage()));
        } catch (ReportUnavailableException ex) {
            String kind = switch (ex.getReason()) {
                case TIMEOUT -> "اجرای کوئری بیش از حد طول کشید. ";
                case UNREACHABLE -> "دیتابیس در دسترس نیست. ";
                case FAILED -> "دیتابیس کوئری را نپذیرفت. ";
            };
            return ResponseEntity.badRequest().body(Map.of("errorMessage", kind + ex.getMessage()));
        }
    }

    @PostMapping("/{id}/toggle")
    public String toggle(@PathVariable Long id, @AuthenticationPrincipal UserDetails principal, RedirectAttributes ra) {
        try {
            ra.addFlashAttribute("success", reports.toggle(id, principal.getUsername())
                    ? "گزارش فعال شد." : "گزارش غیرفعال شد.");
        } catch (IllegalArgumentException ex) {
            ra.addFlashAttribute("error", ex.getMessage());
        }
        return "redirect:/admin/reports";
    }

    @PostMapping("/{id}/delete")
    public String delete(@PathVariable Long id, @AuthenticationPrincipal UserDetails principal, RedirectAttributes ra) {
        try {
            reports.delete(id, principal.getUsername());
            ra.addFlashAttribute("success", "گزارش حذف شد.");
        } catch (IllegalArgumentException ex) {
            ra.addFlashAttribute("error", ex.getMessage());
        }
        return "redirect:/admin/reports";
    }

    /** Audit trail of chat runs and trials. */
    @GetMapping("/runs")
    public String runs(@RequestParam(defaultValue = "") String q, @RequestParam(defaultValue = "0") int page, Model model) {
        model.addAttribute("runs", reports.runs(q, page));
        return "admin/report-runs";
    }

    private String form(Draft draft, Model model) {
        model.addAttribute("report", draft);
        model.addAttribute("parameterTypes", ReportParameter.Type.values());
        model.addAttribute("serverParameters", String.join(",", ReportSql.SERVER_PARAMETERS));
        model.addAttribute("chatbots", adminService.getAllChatBots());
        model.addAttribute("departments", adminService.getAllDepartments());
        model.addAttribute("databaseEnabled", database.isEnabled());
        model.addAttribute("databaseType", database.type());
        model.addAttribute("maxRowsLimit", database.maxRows());
        model.addAttribute("shownRows", Math.min(ReportAnswerService.SHOWN_ROWS, database.maxRows()));
        return "admin/report-form";
    }

    private static Draft draft(Long id, String title, String description, String sqlText, String parameters,
                               Integer maxRows, String totalColumns, boolean enabled, Set<Long> chatbotIds, Set<Long> departmentIds) {
        return new Draft(id, title, description, sqlText, parameters, maxRows, totalColumns, enabled,
                chatbotIds == null ? Set.of() : chatbotIds, departmentIds == null ? Set.of() : departmentIds);
    }
}
