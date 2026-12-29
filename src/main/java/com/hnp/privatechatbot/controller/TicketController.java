package com.hnp.privatechatbot.controller;

import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.service.ChatService;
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
 * End-user support ticketing portal ({@code /tickets}) for submitting and tracking requests
 * directed to the system administrator or a chatbot's manager.
 */
@Controller
@RequestMapping("/tickets")
@RequiredArgsConstructor
public class TicketController {

    private final SupportTicketService ticketService;
    private final ChatService chatService;
    private final UserService userService;

    @GetMapping
    public String list(@RequestParam(defaultValue = "ALL") String status,
                       @RequestParam(defaultValue = "") String q,
                       @RequestParam(defaultValue = "0") int page,
                       Authentication authentication, Model model) {
        User user = actor(authentication);
        model.addAttribute("tickets", ticketService.listUserTickets(user, status, q, page));
        model.addAttribute("status", status);
        model.addAttribute("chatbots", chatService.getAccessibleChatBots(user));
        return "tickets/index";
    }

    @PostMapping
    public String create(@RequestParam(required = false) Long chatbotId,
                         @RequestParam String subject,
                         @RequestParam(defaultValue = "GENERAL") String category,
                         @RequestParam(defaultValue = "NORMAL") String priority,
                         @RequestParam String body,
                         Authentication authentication, RedirectAttributes ra) {
        try {
            long id = ticketService.createTicket(actor(authentication), chatbotId, subject, category, priority, body);
            ra.addFlashAttribute("success", "تیکت شما با موفقیت ثبت شد.");
            return "redirect:/tickets/" + id;
        } catch (SecurityException ex) {
            throw new AccessDeniedException(ex.getMessage(), ex);
        } catch (IllegalArgumentException | IllegalStateException ex) {
            ra.addFlashAttribute("error", ex.getMessage());
            return "redirect:/tickets";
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
            var thread = ticketService.getUserTicket(actor(authentication), id);
            model.addAttribute("ticket", thread.summary());
            model.addAttribute("messages", thread.messages());
            return "tickets/detail";
        } catch (SecurityException ex) {
            throw new AccessDeniedException(ex.getMessage(), ex);
        }
    }

    @PostMapping("/{id}/reply")
    public String reply(@PathVariable long id, @RequestParam String body,
                        Authentication authentication, RedirectAttributes ra) {
        try {
            ticketService.replyByUser(actor(authentication), id, body);
            ra.addFlashAttribute("success", "پاسخ شما ثبت شد.");
        } catch (SecurityException ex) {
            throw new AccessDeniedException(ex.getMessage(), ex);
        } catch (IllegalArgumentException | IllegalStateException ex) {
            ra.addFlashAttribute("error", ex.getMessage());
        }
        return "redirect:/tickets/" + id;
    }

    @PostMapping("/{id}/close")
    public String close(@PathVariable long id, Authentication authentication, RedirectAttributes ra) {
        try {
            ticketService.closeByUser(actor(authentication), id);
            ra.addFlashAttribute("success", "تیکت بسته شد.");
        } catch (SecurityException ex) {
            throw new AccessDeniedException(ex.getMessage(), ex);
        } catch (IllegalArgumentException | IllegalStateException ex) {
            ra.addFlashAttribute("error", ex.getMessage());
        }
        return "redirect:/tickets/" + id;
    }

    private User actor(Authentication authentication) {
        return userService.findByUsername(authentication.getName());
    }
}
