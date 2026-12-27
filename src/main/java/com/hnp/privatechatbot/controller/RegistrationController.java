package com.hnp.privatechatbot.controller;

import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.service.AccessRequestService;
import com.hnp.privatechatbot.service.ChatService;
import com.hnp.privatechatbot.service.UserService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.util.stream.Collectors;

/**
 * Asks for access to a chatbot: {@code /register} without an account and {@code /account/access} for signed-in users.
 * Both answer 404 while {@code app.registration.enabled} is off, whatever a page shows.
 */
@Controller
@RequiredArgsConstructor
public class RegistrationController {

    private final AccessRequestService requests;
    private final ChatService chatService;
    private final UserService users;

    @GetMapping("/register")
    public String form(Model model) {
        require(requests.isPublicFormOpen());
        model.addAttribute("chatbots", requests.openChatBots());
        return "auth/register";
    }

    @PostMapping("/register")
    public String submit(@RequestParam String fullName, @RequestParam String mobile, @RequestParam long chatbotId,
                         @RequestParam(defaultValue = "") String note, HttpServletRequest request, RedirectAttributes flash) {
        require(requests.isPublicFormOpen());
        try {
            requests.submit(chatbotId, fullName, mobile, note, request.getRemoteAddr());
            flash.addFlashAttribute("successMsg",
                    "درخواست شما ثبت شد. پس از تأیید مدیر چت‌بات، با همین شماره همراه و کد یک‌بارمصرف وارد شوید.");
        } catch (IllegalArgumentException ex) {
            flash.addFlashAttribute("errorMsg", ex.getMessage());
            flash.addFlashAttribute("fullName", fullName);
            flash.addFlashAttribute("mobile", mobile);
            flash.addFlashAttribute("note", note);
        }
        return "redirect:/register";
    }

    @GetMapping("/account/access")
    public String ownRequests(Authentication authentication, Model model) {
        require(requests.isEnabled());
        User user = users.findByUsername(authentication.getName());
        var usable = chatService.getAccessibleChatBots(user).stream().map(bot -> bot.getId()).collect(Collectors.toSet());
        model.addAttribute("chatbots", requests.openChatBots().stream().filter(bot -> !usable.contains(bot.getId())).toList());
        model.addAttribute("requests", requests.requestsOf(user));
        return "account/access";
    }

    @PostMapping("/account/access")
    public String submitOwn(@RequestParam long chatbotId, @RequestParam(defaultValue = "") String note,
                            Authentication authentication, RedirectAttributes flash) {
        require(requests.isEnabled());
        try {
            requests.submit(users.findByUsername(authentication.getName()), chatbotId, note);
            flash.addFlashAttribute("successMsg", "درخواست شما برای مدیر چت‌بات ثبت شد.");
        } catch (IllegalArgumentException ex) {
            flash.addFlashAttribute("errorMsg", ex.getMessage());
        }
        return "redirect:/account/access";
    }

    private static void require(boolean available) {
        if (!available) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
    }
}
