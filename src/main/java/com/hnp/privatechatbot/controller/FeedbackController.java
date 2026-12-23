package com.hnp.privatechatbot.controller;

import com.hnp.privatechatbot.entity.FeedbackReason;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.service.AdminService;
import com.hnp.privatechatbot.service.FeedbackService;
import com.hnp.privatechatbot.service.UserService;
import com.hnp.privatechatbot.util.TextSearch;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.util.Map;

/**
 * Reply ratings: the chat endpoint that stores them and the administrator's review page.
 * The service checks the chat permission. {@code SecurityConfig} guards {@code /admin/feedback}.
 */
@Controller
@RequiredArgsConstructor
public class FeedbackController {

    private final FeedbackService feedbackService;
    private final UserService userService;
    private final AdminService adminService;

    /** Rating sent by the chat page. Reason and comment are optional. */
    public record RatingRequest(Boolean helpful, FeedbackReason reason, String comment) {}

    /** Creates or replaces the caller's rating of one of their own replies. */
    @PutMapping("/api/chat/message/{messageId}/feedback")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> rate(@PathVariable Long messageId,
                                                    @RequestBody RatingRequest request,
                                                    @AuthenticationPrincipal UserDetails principal) {
        if (request.helpful() == null) {
            return failure(400, "نوع بازخورد مشخص نیست");
        }
        return apply(principal, user -> feedbackService.rate(
                user, messageId, request.helpful(), request.reason(), request.comment()));
    }

    /** Withdraws the caller's rating. */
    @DeleteMapping("/api/chat/message/{messageId}/feedback")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> withdraw(@PathVariable Long messageId,
                                                        @AuthenticationPrincipal UserDetails principal) {
        return apply(principal, user -> feedbackService.withdraw(user, messageId));
    }

    /** Review queue. It opens on unresolved negative ratings. */
    @GetMapping("/admin/feedback")
    public String page(@RequestParam(defaultValue = "negative") String rating,
                       @RequestParam(defaultValue = "open") String state,
                       @RequestParam(required = false) Long botId,
                       @RequestParam(defaultValue = "") String q,
                       @RequestParam(defaultValue = "0") int page,
                       Model model) {
        Boolean helpful = switch (rating) {
            case "positive" -> Boolean.TRUE;
            case "all" -> null;
            default -> Boolean.FALSE;
        };
        Boolean reviewed = switch (state) {
            case "reviewed" -> Boolean.TRUE;
            case "all" -> null;
            default -> Boolean.FALSE;
        };
        model.addAttribute("queue", feedbackService.queue(q, helpful, reviewed, botId, page));
        model.addAttribute("query", TextSearch.clean(q));
        model.addAttribute("rating", rating);
        model.addAttribute("state", state);
        model.addAttribute("botId", botId);
        model.addAttribute("chatbots", adminService.getAllChatBots());
        return "admin/feedback";
    }

    /** Saves the reviewer's note and state, then returns to the same filter. */
    @PostMapping("/admin/feedback/{id}/review")
    public String review(@PathVariable Long id,
                         @RequestParam boolean reviewed,
                         @RequestParam(required = false) String note,
                         @RequestParam(defaultValue = "negative") String rating,
                         @RequestParam(defaultValue = "open") String state,
                         @RequestParam(required = false) Long botId,
                         @RequestParam(defaultValue = "") String q,
                         @RequestParam(defaultValue = "0") int page,
                         @AuthenticationPrincipal UserDetails principal,
                         RedirectAttributes ra) {
        try {
            feedbackService.review(id, reviewed, note, principal.getUsername());
            ra.addFlashAttribute("success", reviewed ? "بازخورد بررسی‌شده ثبت شد." : "بازخورد به صف بررسی برگشت.");
        } catch (IllegalArgumentException ex) {
            ra.addFlashAttribute("error", ex.getMessage());
        }
        ra.addAttribute("rating", rating);
        ra.addAttribute("state", state);
        if (botId != null) ra.addAttribute("botId", botId);
        if (!q.isBlank()) ra.addAttribute("q", q);
        if (page > 0) ra.addAttribute("page", page);
        return "redirect:/admin/feedback";
    }

    private ResponseEntity<Map<String, Object>> apply(UserDetails principal, java.util.function.Consumer<User> action) {
        try {
            action.accept(userService.findByUsername(principal.getUsername()));
            return ResponseEntity.ok(Map.of("success", true));
        } catch (SecurityException ex) {
            return failure(403, ex.getMessage());
        } catch (IllegalArgumentException ex) {
            return failure(404, ex.getMessage());
        } catch (DataIntegrityViolationException ex) {
            // Two tabs rated the same reply at once, or the reply was regenerated meanwhile.
            return failure(409, "بازخورد ثبت نشد. صفحه را تازه کنید و دوباره امتحان کنید.");
        }
    }

    private static ResponseEntity<Map<String, Object>> failure(int status, String message) {
        return ResponseEntity.status(status).body(Map.of("success", false, "errorMessage", message));
    }
}
