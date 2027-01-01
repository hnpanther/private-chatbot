package com.hnp.privatechatbot.controller;

import com.hnp.privatechatbot.dto.RagCitationDto;
import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.entity.MessageFeedback;
import com.hnp.privatechatbot.entity.TestQuestion;
import com.hnp.privatechatbot.entity.TestRun;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.repository.MessageFeedbackRepository;
import com.hnp.privatechatbot.service.AdminService;
import com.hnp.privatechatbot.service.TestEvaluationService;
import com.hnp.privatechatbot.service.UserService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Admin controller for Phase 16 Per-Chatbot Answer-Quality Test Questions &amp; Runs ({@code /admin/tests}).
 */
@Controller
@RequestMapping("/admin/tests")
@RequiredArgsConstructor
@Slf4j
public class TestEvaluationAdminController {

    private final TestEvaluationService testService;
    private final AdminService adminService;
    private final UserService userService;
    private final MessageFeedbackRepository feedbackRepository;

    @GetMapping
    public String page(@RequestParam(required = false) Long botId,
                       @RequestParam(required = false) Long runId,
                       @RequestParam(required = false) Long baseRunId,
                       @RequestParam(required = false) Long targetRunId,
                       @RequestParam(required = false) Long fromFeedbackId,
                       Authentication authentication,
                       Model model) {
        List<ChatBot> bots = adminService.getAllChatBots();
        Map<Long, String> botNames = new LinkedHashMap<>();
        bots.forEach(b -> botNames.put(b.getId(), b.getName()));

        // Support prefilling from /admin/feedback ("Add to test questions") only when actor is authorized to review feedback (Sec #4).
        String prefillQuestion = null;
        String prefillSources = null;
        boolean isFullAdmin = authentication != null && authentication.getAuthorities().stream()
                .anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()));
        boolean canReviewFeedback = isFullAdmin || (authentication != null && authentication.getAuthorities().stream()
                .anyMatch(a -> "PERM_ADMIN_REVIEW_FEEDBACK".equals(a.getAuthority())));
        if (fromFeedbackId != null && canReviewFeedback) {
            Optional<TestEvaluationService.FeedbackPrefill> prefillOpt =
                    testService.prefillFromFeedback(fromFeedbackId, isFullAdmin);
            if (prefillOpt.isPresent()) {
                TestEvaluationService.FeedbackPrefill prefill = prefillOpt.get();
                if (prefill.chatbotId() != null) {
                    botId = prefill.chatbotId();
                }
                prefillQuestion = prefill.question();
                prefillSources = prefill.sources();
            }
        }

        Long selectedBotId = botId != null ? botId : (bots.isEmpty() ? null : bots.getFirst().getId());
        List<TestQuestion> questions = testService.listQuestions(selectedBotId);
        List<TestRun> runs = testService.listRuns(selectedBotId);

        Map<Long, String> expectedSourcesMap = new LinkedHashMap<>();
        Map<Long, String> requiredFactsMap = new LinkedHashMap<>();
        for (TestQuestion q : questions) {
            expectedSourcesMap.put(q.getId(), String.join("\n", TestEvaluationService.parseStringList(q.getExpectedSourcesJson())));
            requiredFactsMap.put(q.getId(), String.join("\n", TestEvaluationService.parseStringList(q.getRequiredFactsJson())));
        }

        model.addAttribute("chatbots", bots);
        model.addAttribute("botNames", botNames);
        model.addAttribute("selectedBotId", selectedBotId);
        model.addAttribute("questions", questions);
        model.addAttribute("expectedSourcesMap", expectedSourcesMap);
        model.addAttribute("requiredFactsMap", requiredFactsMap);
        model.addAttribute("runs", runs);
        model.addAttribute("baseRunId", baseRunId);
        model.addAttribute("targetRunId", targetRunId);
        model.addAttribute("prefillQuestion", prefillQuestion);
        model.addAttribute("prefillSources", prefillSources);

        if (runId != null) {
            testService.findRun(runId).ifPresent(r -> {
                model.addAttribute("selectedRun", r);
                model.addAttribute("runResults", testService.listResults(runId));
            });
        }
        if (baseRunId != null && targetRunId != null && !baseRunId.equals(targetRunId)) {
            try {
                model.addAttribute("comparison", testService.compareRuns(baseRunId, targetRunId));
            } catch (IllegalArgumentException ex) {
                model.addAttribute("error", ex.getMessage());
            }
        }
        return "admin/tests";
    }

    @PostMapping("/questions/save")
    public String saveQuestion(@RequestParam(required = false) Long id,
                               @RequestParam Long chatbotId,
                               @RequestParam String question,
                               @RequestParam(defaultValue = "") String expectedSources,
                               @RequestParam(defaultValue = "") String requiredFacts,
                               @RequestParam(defaultValue = "false") boolean expectNoAnswer,
                               @RequestParam(defaultValue = "") String category,
                               @RequestParam(defaultValue = "") String note,
                               @RequestParam(defaultValue = "true") boolean enabled,
                               Authentication authentication,
                               RedirectAttributes ra) {
        try {
            testService.saveQuestion(id, chatbotId, question, expectedSources, requiredFacts,
                    expectNoAnswer, category, note, enabled,
                    authentication != null ? authentication.getName() : "admin");
            ra.addFlashAttribute("success", "سؤال آزمون با موفقیت ذخیره شد.");
        } catch (Exception e) {
            ra.addFlashAttribute("error", e.getMessage());
        }
        return "redirect:/admin/tests?botId=" + chatbotId;
    }

    @PostMapping("/questions/{id}/toggle")
    public String toggleQuestion(@PathVariable Long id, @RequestParam Long botId, RedirectAttributes ra) {
        try {
            testService.toggleQuestionEnabled(id);
            ra.addFlashAttribute("success", "وضعیت سؤال آزمون تغییر کرد.");
        } catch (Exception e) {
            ra.addFlashAttribute("error", e.getMessage());
        }
        return "redirect:/admin/tests?botId=" + botId;
    }

    @PostMapping("/questions/{id}/delete")
    public String deleteQuestion(@PathVariable Long id, @RequestParam Long botId, RedirectAttributes ra) {
        try {
            testService.deleteQuestion(id);
            ra.addFlashAttribute("success", "سؤال آزمون حذف شد.");
        } catch (Exception e) {
            ra.addFlashAttribute("error", e.getMessage());
        }
        return "redirect:/admin/tests?botId=" + botId;
    }

    @PostMapping("/questions/{id}/copy")
    public String copyQuestion(@PathVariable Long id,
                               @RequestParam Long botId,
                               @RequestParam Long targetBotId,
                               Authentication authentication,
                               RedirectAttributes ra) {
        try {
            testService.copyQuestionToBot(id, targetBotId, authentication != null ? authentication.getName() : "admin");
            ra.addFlashAttribute("success", "سؤال آزمون در چت‌بات مقصد کپی شد (با علامت نیازمند بازبینی).");
        } catch (Exception e) {
            ra.addFlashAttribute("error", e.getMessage());
        }
        return "redirect:/admin/tests?botId=" + botId;
    }

    @GetMapping("/questions/export")
    public ResponseEntity<byte[]> exportQuestions(@RequestParam Long botId) {
        String json = testService.exportQuestionsJson(botId);
        ContentDisposition disp = ContentDisposition.attachment()
                .filename("test-questions-bot-" + botId + ".json", StandardCharsets.UTF_8)
                .build();
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, disp.toString())
                .contentType(MediaType.APPLICATION_JSON)
                .body(json.getBytes(StandardCharsets.UTF_8));
    }

    @PostMapping("/questions/import")
    public String importQuestions(@RequestParam Long botId,
                                  @RequestParam("file") MultipartFile file,
                                  Authentication authentication,
                                  RedirectAttributes ra) {
        try {
            if (file == null || file.isEmpty()) {
                throw new IllegalArgumentException("فایل JSON انتخاب نشده است.");
            }
            if (file.getSize() > 5_000_000L) {
                throw new IllegalArgumentException("حجم فایل JSON نباید بیشتر از ۵ مگابایت باشد.");
            }
            String raw = new String(file.getBytes(), StandardCharsets.UTF_8);
            int added = testService.importQuestionsJson(botId, raw, authentication != null ? authentication.getName() : "admin");
            ra.addFlashAttribute("success", "تعداد " + added + " سؤال جدید از فایل JSON وارد شد.");
        } catch (Exception e) {
            ra.addFlashAttribute("error", e.getMessage());
        }
        return "redirect:/admin/tests?botId=" + botId;
    }

    @PostMapping("/runs/start")
    public String startRun(@RequestParam Long botId,
                           @RequestParam(defaultValue = "SOURCES_ONLY") TestRun.Mode mode,
                           Authentication authentication,
                           RedirectAttributes ra) {
        try {
            User actor = userService.findByUsername(authentication.getName());
            TestRun run = testService.startRun(botId, mode, actor);
            ra.addFlashAttribute("success", "اجرای آزمون #" + run.getId() + " در پس‌زمینه آغاز شد.");
            return "redirect:/admin/tests?botId=" + botId + "&runId=" + run.getId();
        } catch (Exception e) {
            ra.addFlashAttribute("error", e.getMessage());
            return "redirect:/admin/tests?botId=" + botId;
        }
    }

    @PostMapping("/runs/{runId}/cancel")
    public String cancelRun(@PathVariable Long runId, @RequestParam Long botId, RedirectAttributes ra) {
        testService.cancelRun(runId);
        ra.addFlashAttribute("success", "درخواست لغو اجرای آزمون #" + runId + " ثبت شد.");
        return "redirect:/admin/tests?botId=" + botId + "&runId=" + runId;
    }

    @PostMapping("/results/{resultId}/override")
    public String overrideResult(@PathVariable Long resultId,
                                 @RequestParam Long botId,
                                 @RequestParam Long runId,
                                 @RequestParam(defaultValue = "") String overrideStatus,
                                 @RequestParam(defaultValue = "") String note,
                                 RedirectAttributes ra) {
        try {
            testService.overrideResult(resultId, overrideStatus, note);
            ra.addFlashAttribute("success", "نتیجه بازبینی دستی ثبت شد.");
        } catch (Exception e) {
            ra.addFlashAttribute("error", e.getMessage());
        }
        return "redirect:/admin/tests?botId=" + botId + "&runId=" + runId;
    }
}
