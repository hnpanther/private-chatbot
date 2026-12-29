package com.hnp.privatechatbot.controller;

import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.service.SupportTicketService;
import com.hnp.privatechatbot.service.UserService;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.io.IOException;

/**
 * Admin and chatbot/department manager support ticket queue ({@code /admin/tickets}).
 */
@Controller
@RequestMapping("/admin/tickets")
@RequiredArgsConstructor
public class TicketAdminController {

    private final SupportTicketService ticketService;
    private final UserService userService;

    @GetMapping
    public String list(@RequestParam(defaultValue = "ALL") String status,
                       @RequestParam(required = false) Long botId,
                       @RequestParam(defaultValue = "") String q,
                       @RequestParam(defaultValue = "0") int page,
                       Authentication authentication, Model model) {
        User actor = actor(authentication);
        try {
            model.addAttribute("tickets", ticketService.listAdminTickets(actor, status, botId, q, page));
            model.addAttribute("openCount", ticketService.countOpenForAdmin(actor));
            model.addAttribute("chatbots", ticketService.manageableChatBots(actor));
            model.addAttribute("status", status);
            model.addAttribute("botId", botId);
            model.addAttribute("globalManager", ticketService.isGlobalTicketManager(actor));
            return "admin/tickets";
        } catch (SecurityException ex) {
            throw new AccessDeniedException(ex.getMessage(), ex);
        }
    }

    /** A ticket that does not exist is a missing page. The other actions answer with a message on the page. */
    @ExceptionHandler(IllegalArgumentException.class)
    public void notFound(HttpServletResponse response) throws IOException {
        response.sendError(HttpServletResponse.SC_NOT_FOUND);
    }

    @GetMapping("/{id}")
    public String detail(@PathVariable long id, Authentication authentication, Model model) {
        try {
            var thread = ticketService.getAdminTicket(actor(authentication), id);
            model.addAttribute("ticket", thread.summary());
            model.addAttribute("messages", thread.messages());
            return "admin/ticket-detail";
        } catch (SecurityException ex) {
            throw new AccessDeniedException(ex.getMessage(), ex);
        }
    }

    @PostMapping("/{id}/reply")
    public String reply(@PathVariable long id,
                        @RequestParam String body,
                        @RequestParam(defaultValue = "ANSWERED") String nextStatus,
                        Authentication authentication, RedirectAttributes ra) {
        try {
            ticketService.replyByStaff(actor(authentication), id, body, nextStatus);
            ra.addFlashAttribute("success", "پاسخ ثبت شد و وضعیت تیکت به‌روز شد.");
        } catch (SecurityException ex) {
            throw new AccessDeniedException(ex.getMessage(), ex);
        } catch (IllegalArgumentException | IllegalStateException ex) {
            ra.addFlashAttribute("error", ex.getMessage());
        }
        return "redirect:/admin/tickets/" + id;
    }

    @PostMapping("/{id}/status")
    public String changeStatus(@PathVariable long id, @RequestParam String status,
                               Authentication authentication, RedirectAttributes ra) {
        try {
            ticketService.changeStatusByStaff(actor(authentication), id, status);
            ra.addFlashAttribute("success", "وضعیت تیکت تغییر کرد.");
        } catch (SecurityException ex) {
            throw new AccessDeniedException(ex.getMessage(), ex);
        } catch (IllegalArgumentException | IllegalStateException ex) {
            ra.addFlashAttribute("error", ex.getMessage());
        }
        return "redirect:/admin/tickets/" + id;
    }

    private User actor(Authentication authentication) {
        return userService.findByUsername(authentication.getName());
    }
}
