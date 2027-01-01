package com.hnp.privatechatbot.controller;

import com.hnp.privatechatbot.dto.RagCitationDto;
import com.hnp.privatechatbot.entity.AttachmentFormat;
import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.entity.ChatSession;
import com.hnp.privatechatbot.entity.FeedbackReason;
import com.hnp.privatechatbot.entity.Permission;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.service.ChatAttachmentPolicyService;
import com.hnp.privatechatbot.service.ChatAttachmentService;
import com.hnp.privatechatbot.service.ChatService;
import com.hnp.privatechatbot.service.ChatbotAccessService;
import com.hnp.privatechatbot.service.FeedbackService;
import com.hnp.privatechatbot.service.RichReply;
import com.hnp.privatechatbot.service.UserService;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.util.List;
import java.util.HashMap;

/**
 * Serves the main chat workspace UI (Thymeleaf SSR), projecting role-based UI capabilities
 * onto the view model:
 * <ul>
 *   <li>{@code canViewCitations} — true for {@code ROLE_ADMIN}, {@code ROLE_DEPT_ADMIN}, and custom groups
 *       with {@link Permission#CHAT_VIEW_CITATIONS}; false for regular {@code ROLE_USER}.</li>
 *   <li>{@code canToggleThinking} — true when user holds {@link Permission#CHAT_THINKING_TOGGLE}.</li>
 *   <li>{@code canUseAdvancedTools} — true when user holds {@link Permission#CHAT_ADVANCED_TOOLS}.</li>
 * </ul>
 */
@Controller
@RequestMapping("/chat")
@RequiredArgsConstructor
@Slf4j
public class ChatController {

    private final ChatService chatService;
    private final UserService userService;
    private final ChatAttachmentPolicyService attachmentPolicy;
    private final ChatAttachmentService attachments;
    private final FeedbackService feedbackService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ChatbotAccessService chatbotAccessService;

    /** A deleted conversation or a chatbot of another department is a missing page, not a failure of the application. */
    @ExceptionHandler(IllegalArgumentException.class)
    public void notFound(IllegalArgumentException ex, HttpServletResponse response) throws IOException {
        log.info("Chat page not found: {}", ex.getMessage());
        response.sendError(HttpServletResponse.SC_NOT_FOUND);
    }

    /** Renders the chat home page with the list of accessible chatbots. */
    @GetMapping
    public String chatHome(@AuthenticationPrincipal UserDetails principal, Model model) {
        log.debug("GET /chat: user={}", principal.getUsername());
        User user = userService.findByUsername(principal.getUsername());
        List<ChatBot> chatBots = chatService.getAccessibleChatBots(user);
        model.addAttribute("chatBots", chatBots);
        model.addAttribute("currentUser", user);
        populateCapabilityFlags(user, null, model);
        return "chat/index";
    }

    /** Renders the chat page with a specific chatbot selected and optional session history. */
    @GetMapping("/{chatbotId}")
    public String chatWithBot(@PathVariable Long chatbotId,
                              @RequestParam(required = false) Long sessionId,
                              @AuthenticationPrincipal UserDetails principal,
                              Model model) {
        log.debug("GET /chat/{}: user={}, sessionId={}", chatbotId, principal.getUsername(), sessionId);
        User user = userService.findByUsername(principal.getUsername());
        List<ChatBot> chatBots = chatService.getAccessibleChatBots(user);

        ChatBot selectedBot = chatBots.stream()
                .filter(b -> b.getId().equals(chatbotId))
                .findFirst()
                .orElseThrow(() -> {
                    log.warn("Chatbot not found or access denied: chatbotId={}, user={}", chatbotId, user.getUsername());
                    return new IllegalArgumentException("Chatbot not found or access denied: " + chatbotId);
                });

        List<ChatSession> sessions = chatService.getUserSessions(user, selectedBot);

        populateCapabilityFlags(user, selectedBot, model);
        boolean canViewCitations = Boolean.TRUE.equals(model.getAttribute("canViewCitations"));

        ChatSession activeSession = null;
        if (sessionId != null) {
            activeSession = chatService.getSession(sessionId, user);
            // Enforce route-to-session chatbot binding so history cannot be rendered under another bot's privileges (A04).
            if (activeSession.getChatBot() == null || !selectedBot.getId().equals(activeSession.getChatBot().getId())) {
                log.warn("Cross-bot session mismatch: routeChatbotId={}, sessionId={}, sessionBotId={}, user={}",
                        chatbotId, sessionId,
                        activeSession.getChatBot() != null ? activeSession.getChatBot().getId() : null,
                        user.getUsername());
                throw new IllegalArgumentException("Session does not belong to the requested chatbot");
            }
            var messages = chatService.getSessionMessages(activeSession);
            var displayBlocks = new HashMap<Long, String>();
            var displayCitations = new HashMap<Long, String>();
            ChatBot sessionBot = activeSession.getChatBot();
            for (var message : messages) {
                var visible = chatService.presentCitationsWithResolvedPermission(user, message.getRagSources(), canViewCitations);
                if (!visible.isEmpty()) displayCitations.put(message.getId(), RagCitationDto.toJson(visible));
                displayBlocks.put(message.getId(), RichReply.displayBlocks(sessionBot, message));
            }
            model.addAttribute("displayCitations", displayCitations);
            model.addAttribute("displayBlocks", displayBlocks);
            model.addAttribute("messages", messages);
            model.addAttribute("ratings", feedbackService.ratings(activeSession));
        }

        model.addAttribute("chatBots", chatBots);
        model.addAttribute("selectedBot", selectedBot);
        model.addAttribute("sessions", sessions);
        List<String> sessionFolders = sessions.stream()
                .map(ChatSession::getFolderName)
                .filter(f -> f != null && !f.isBlank())
                .distinct()
                .sorted()
                .toList();
        model.addAttribute("sessionFolders", sessionFolders);
        model.addAttribute("sessionsWithFiles", attachments.sessionIdsWithFiles(user, selectedBot));
        model.addAttribute("activeSession", activeSession);
        model.addAttribute("currentUser", user);
        return "chat/index";
    }

    private void populateCapabilityFlags(User user, ChatBot selectedBot, Model model) {
        boolean isAdmin = user.hasRole("ROLE_ADMIN");
        // Resolved once, because every evaluation reads the managers and departments of the chatbot.
        java.util.Set<Permission> granted = chatbotAccessService != null && selectedBot != null
                ? chatbotAccessService.effectivePermissionsForChatBot(user, selectedBot) : user.getEffectivePermissions();
        model.addAttribute("canViewCitations", isAdmin || granted.contains(Permission.CHAT_VIEW_CITATIONS));
        model.addAttribute("canToggleThinking", isAdmin || granted.contains(Permission.CHAT_THINKING_TOGGLE));
        model.addAttribute("canUseAdvancedTools", isAdmin || granted.contains(Permission.CHAT_ADVANCED_TOOLS));
        model.addAttribute("canGiveFeedback", granted.contains(Permission.CHAT_FEEDBACK));
        model.addAttribute("feedbackReasons", FeedbackReason.values());
        model.addAttribute("canCopyReply", isAdmin || granted.contains(Permission.CHAT_COPY_REPLY));
        model.addAttribute("canCopyCode", isAdmin || granted.contains(Permission.CHAT_COPY_CODE));
        model.addAttribute("canDownloadVisual", isAdmin || granted.contains(Permission.CHAT_DOWNLOAD_VISUAL));
        ChatAttachmentPolicyService.Policy files = selectedBot != null
                ? attachmentPolicy.resolveForChatBot(user, selectedBot)
                : attachmentPolicy.resolve(user);
        model.addAttribute("canAttachFile", files.canUpload());
        model.addAttribute("canDownloadAttachment", files.canDownload());
        model.addAttribute("canDownloadImage", files.canDownloadImage());
        model.addAttribute("canViewImageThumbnail", files.canViewThumbnail());
        model.addAttribute("canViewOcrText", files.canViewOcr());
        model.addAttribute("attachmentMaxBytes", files.maxBytes());
        model.addAttribute("attachmentFormats", files.formats());
        model.addAttribute("attachmentMaxFiles", files.maxFilesPerMessage());
        model.addAttribute("attachmentExtensions", extensions(files.formats()));
    }

    /** JPEG also accepts the {@code jpg} filename alias. */
    private static java.util.List<String> extensions(java.util.Set<AttachmentFormat> formats) {
        java.util.List<String> names = new java.util.ArrayList<>();
        if (formats == null) {
            return names;
        }
        for (AttachmentFormat format : formats) {
            names.add(format.getExtension());
            if (format == AttachmentFormat.JPEG) {
                names.add("jpg");
            }
        }
        return names;
    }
}
