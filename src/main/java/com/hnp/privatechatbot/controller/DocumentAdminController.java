package com.hnp.privatechatbot.controller;

import com.hnp.privatechatbot.dto.PageView;
import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.entity.KnowledgeDocument;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.repository.DocumentFilters;
import com.hnp.privatechatbot.service.AdminService;
import com.hnp.privatechatbot.service.DocumentCatalogService;
import com.hnp.privatechatbot.service.KnowledgeDocumentService;
import com.hnp.privatechatbot.service.UserService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Admin controller for managing uploaded RAG Knowledge Base documents ({@code /admin/documents}).
 *
 * <p>Accessible by {@code ROLE_ADMIN} (system-wide, including global shared documents) and
 * {@code ROLE_DEPT_ADMIN} (scoped strictly to chatbots and documents within their departments).
 */
@Controller
@RequestMapping("/admin/documents")
@RequiredArgsConstructor
@Slf4j
public class DocumentAdminController {

    private final KnowledgeDocumentService documentService;
    private final AdminService adminService;
    private final DocumentCatalogService catalog;
    private final UserService userService;
    private final com.hnp.privatechatbot.service.ChatbotAccessService accessService;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.hnp.privatechatbot.repository.RoleRepository roleRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.hnp.privatechatbot.service.AppSettingService appSettingService;

    /** Shown to the browser, so an oversized file is refused before it is sent. */
    @org.springframework.beans.factory.annotation.Value("${spring.servlet.multipart.max-file-size:50MB}")
    private org.springframework.util.unit.DataSize maxFileSize = org.springframework.util.unit.DataSize.ofMegabytes(50);

    /** Renders the RAG Knowledge Base management page with multi-file upload and per-chatbot scoping. */
    @GetMapping
    public String documentsPage(@RequestParam(defaultValue = "") String q,
                                @RequestParam(required = false) Long botId,
                                @RequestParam(defaultValue = "ALL") DocumentFilters.State state,
                                @RequestParam(defaultValue = "0") int page,
                                Authentication authentication, Model model) {
        boolean fullAdmin = isFullAdmin(authentication);
        User actor = resolveActor(authentication);

        var docs = documentService.searchDocuments(actor, fullAdmin, q, botId, state, page);
        List<ChatBot> bots;
        if (fullAdmin) {
            bots = adminService.getAllChatBots();
        } else {
            List<ChatBot> fromService = documentService.listAuthorizedRagChatBots(actor, false);
            boolean deptDocManager = actor == null
                    || actor.hasRole("ROLE_DEPT_ADMIN")
                    || actor.hasPermission(com.hnp.privatechatbot.entity.Permission.DEPT_MANAGE_DOCUMENTS);
            if (fromService != null && !fromService.isEmpty()) {
                bots = fromService;
            } else if (deptDocManager) {
                var direct = actor != null && actor.getDepartments() != null
                        ? actor.getDepartments()
                        : Collections.<com.hnp.privatechatbot.entity.Department>emptySet();
                var expanded = adminService.expandDepartmentsWithDescendants(direct);
                bots = adminService.getChatBotsForDepartments(
                        expanded != null && !expanded.isEmpty() ? expanded : direct);
            } else {
                bots = Collections.emptyList();
            }
        }

        model.addAttribute("maxFileBytes", maxFileSize.toBytes());
        model.addAttribute("jobs", documentService.jobViews(docs.rows()));

        if (canEditCatalog(authentication)) {
            model.addAttribute("catalogEntries", catalog.entries(
                    docs.rows().stream().map(KnowledgeDocument::getId).toList()));
            model.addAttribute("catalogTypes", catalog.types());
        }
        model.addAttribute("documents", docs);
        model.addAttribute("categories", accessService.categories());
        model.addAttribute("documentCategories", accessService.categoriesByDocument(docs.rows()));
        model.addAttribute("documentAllowedRoles", accessService.allowedRolesByDocument(docs.rows()));
        model.addAttribute("documentAllowedUsers", accessService.allowedUsersByDocument(docs.rows()));
        if (roleRepository != null) {
            model.addAttribute("roles", roleRepository.findAll().stream()
                    .filter(r -> !"ROLE_ADMIN".equals(r.getName())).toList());
        }
        model.addAttribute("chatbots", bots);
        model.addAttribute("isFullAdmin", fullAdmin);
        var counts = documentService.countDocuments(actor, fullAdmin);
        model.addAttribute("counts", counts);
        if (fullAdmin && appSettingService != null) {
            model.addAttribute("embeddingStatus", appSettingService.checkEmbeddingFingerprint(counts.indexed() > 0));
        }
        model.addAttribute("botId", botId);
        model.addAttribute("state", state.name());
        return "admin/documents";
    }

    /**
     * Lightweight JSON polling endpoint consumed by the Knowledge Base page while background
     * Apache Tika extraction or vector embedding jobs are in progress. The totals cover every document of
     * the caller, and the rows only the documents shown on the page.
     */
    @GetMapping("/status")
    @ResponseBody
    public Map<String, Object> documentStatuses(@RequestParam(defaultValue = "") List<Long> ids,
                                                Authentication authentication) {
        boolean fullAdmin = isFullAdmin(authentication);
        User actor = resolveActor(authentication);
        var docs = documentService.findDocuments(actor, fullAdmin, ids.stream().limit(PageView.SIZE).toList());
        var jobs = documentService.jobViews(docs);
        List<Map<String, Object>> rows = docs.stream()
                .map(d -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", d.getId());
                    m.put("status", d.getStatus().name());
                    m.put("job",jobs.get(d.getId()));
                    m.put("chunkCount", d.getChunkCount());
                    m.put("pageCount", d.getPageCount());
                    m.put("ocrUsed", d.isOcrUsed());
                    m.put("errorMessage", d.getErrorMessage() != null ? d.getErrorMessage() : "");
                    return m;
                })
                .toList();
        return Map.of("counts", documentService.countDocuments(actor, fullAdmin), "documents", rows);
    }

    /** Uploads one or multiple files to local {@code data/} storage and queues RAG indexing. */
    @PostMapping("/upload")
    public String uploadDocuments(@RequestParam("files") MultipartFile[] files,
                                  @RequestParam(defaultValue = "false") boolean globalScope,
                                  @RequestParam(required = false) List<Long> chatbotIds,
                                  @RequestParam(defaultValue = "") List<Long> categoryIds,
                                  Authentication authentication,
                                  RedirectAttributes ra) {
        boolean fullAdmin = isFullAdmin(authentication);
        User actor = resolveActor(authentication);
        try {
            List<KnowledgeDocument> uploaded = documentService.uploadDocuments(
                    files, globalScope, chatbotIds, actor, fullAdmin);
            if (!categoryIds.isEmpty()) {
                uploaded.forEach(doc -> documentService.setCategories(doc.getId(), categoryIds, actor, fullAdmin));
            }
            long duplicates = java.util.Arrays.stream(files).filter(f -> f != null && !f.isEmpty()).count() - uploaded.size();
            ra.addFlashAttribute("success","اسناد افزوده‌شده به صف " + uploaded.size()
                    + (duplicates > 0 ? " · تکراری در همین محدوده " + duplicates : ""));
        } catch (SecurityException e) {
            throw new AccessDeniedException(e.getMessage(), e);
        } catch (Exception e) {
            log.warn("Document upload failed: {}", e.getMessage());
            ra.addFlashAttribute("error", "خطا در بارگذاری سند: " + e.getMessage());
        }
        return "redirect:/admin/documents";
    }

    /**
     * Stores one file and answers with JSON. The upload dialog sends its selection file by file, so the
     * request size limit applies to each file and one bad file does not reject the rest.
     */
    @PostMapping("/upload-file")
    @ResponseBody
    public java.util.Map<String, String> uploadSingle(@RequestParam("file") MultipartFile file,
                                                      @RequestParam(defaultValue = "false") boolean globalScope,
                                                      @RequestParam(required = false) List<Long> chatbotIds,
                                                      @RequestParam(defaultValue = "") List<Long> categoryIds,
                                                      Authentication authentication) {
        try {
            User actor = resolveActor(authentication);
            boolean fullAdmin = isFullAdmin(authentication);
            List<KnowledgeDocument> added = documentService.uploadDocuments(new MultipartFile[]{file}, globalScope, chatbotIds,
                    actor, fullAdmin);
            if (!categoryIds.isEmpty()) {
                added.forEach(doc -> documentService.setCategories(doc.getId(), categoryIds, actor, fullAdmin));
            }
            return java.util.Map.of("status", added.isEmpty() ? "DUPLICATE" : "ADDED");
        } catch (SecurityException e) {
            throw new AccessDeniedException(e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            return java.util.Map.of("status", "ERROR", "message", String.valueOf(e.getMessage()));
        } catch (Exception e) {
            log.warn("Document upload failed", e);
            return java.util.Map.of("status", "ERROR", "message", "ذخیرهٔ فایل ممکن نشد");
        }
    }

    /**
     * Deletes the selected documents. Every document passes the same access check as a single deletion and
     * uses its own transaction, so a refused document is reported without blocking the permitted ones.
     */
    @PostMapping("/delete")
    public String deleteDocuments(@RequestParam List<Long> ids, Authentication authentication, RedirectAttributes ra) {
        boolean fullAdmin = isFullAdmin(authentication);
        User actor = resolveActor(authentication);
        int deleted = 0;
        int denied = 0;
        int failed = 0;
        for (Long id : new java.util.LinkedHashSet<>(ids)) {
            try {
                documentService.deleteDocument(id, actor, fullAdmin);
                deleted++;
            } catch (SecurityException e) {
                denied++;
                log.warn("Bulk deletion refused: documentId={}, actor={}", id, authentication.getName());
            } catch (Exception e) {
                failed++;
                log.warn("Bulk deletion failed: documentId={}, reason={}", id, e.getMessage());
            }
        }
        if (deleted > 0) {
            ra.addFlashAttribute("success", deleted + " سند با فایل و قطعات برداری آن حذف شد.");
        }
        if (denied + failed > 0) {
            ra.addFlashAttribute("error", (denied > 0 ? denied + " سند خارج از محدودهٔ دسترسی شما بود و حذف نشد. " : "")
                    + (failed > 0 ? failed + " سند حذف نشد یا از قبل حذف شده بود." : ""));
        }
        return "redirect:/admin/documents";
    }

    /** Enables or disables one or more documents. Access is checked for each document, as in bulk deletion. */
    @PostMapping("/enabled")
    public String setDocumentsEnabled(@RequestParam List<Long> ids, @RequestParam boolean enabled,
                                      Authentication authentication, RedirectAttributes ra) {
        boolean fullAdmin = isFullAdmin(authentication);
        User actor = resolveActor(authentication);
        int changed = 0;
        int refused = 0;
        for (Long id : new java.util.LinkedHashSet<>(ids)) {
            try {
                documentService.setEnabled(id, enabled, actor, fullAdmin);
                changed++;
            } catch (Exception e) {
                refused++;
                log.warn("Document state could not be changed: documentId={}, enabled={}, reason={}", id, enabled, e.getMessage());
            }
        }
        if (changed > 0) {
            ra.addFlashAttribute("success", changed + (enabled
                    ? " سند فعال است و در پاسخ‌ها استفاده می‌شود."
                    : " سند غیرفعال است و تا فعال‌شدن دوباره در پاسخ‌ها استفاده نمی‌شود."));
        }
        if (refused > 0) {
            ra.addFlashAttribute("error", refused + " سند تغییر نکرد. دسترسی خود یا وجود سند را بررسی کنید.");
        }
        return "redirect:/admin/documents";
    }

    /** Marks documents as valid, superseded or draft. {@code AUTO} returns them to the automatic comparison of revisions. */
    @PostMapping("/validity")
    public String setDocumentsValidity(@RequestParam List<Long> ids, @RequestParam String validity,
                                       Authentication authentication, RedirectAttributes ra) {
        KnowledgeDocument.Validity value;
        try {
            value = "AUTO".equals(validity) ? null : KnowledgeDocument.Validity.valueOf(validity);
        } catch (IllegalArgumentException e) {
            ra.addFlashAttribute("error", "وضعیت اعتبار انتخاب‌شده معتبر نیست.");
            return "redirect:/admin/documents";
        }
        boolean fullAdmin = isFullAdmin(authentication);
        User actor = resolveActor(authentication);
        int changed = 0;
        int refused = 0;
        for (Long id : new java.util.LinkedHashSet<>(ids)) {
            try {
                documentService.setValidity(id, value, actor, fullAdmin);
                changed++;
            } catch (Exception e) {
                refused++;
                log.warn("Document validity could not be changed: documentId={}, validity={}, reason={}", id, validity, e.getMessage());
            }
        }
        if (changed > 0) {
            ra.addFlashAttribute("success", changed + switch (validity) {
                case "SUPERSEDED" -> " سند منسوخ شد و فقط در سؤال دربارهٔ نسخه‌های قبلی استفاده می‌شود.";
                case "DRAFT" -> " سند پیش‌نویس است و در پاسخ‌ها استفاده نمی‌شود.";
                case "AUTO" -> " سند به تشخیص خودکار نسخهٔ معتبر برگشت.";
                default -> " سند معتبر است و در پاسخ‌ها استفاده می‌شود.";
            });
        }
        if (refused > 0) {
            ra.addFlashAttribute("error", refused + " سند تغییر نکرد. دسترسی خود یا وجود سند را بررسی کنید.");
        }
        return "redirect:/admin/documents";
    }

    /** Adds one category to the selected documents, or removes it. */
    @PostMapping("/category")
    public String changeCategory(@RequestParam List<Long> ids, @RequestParam(required = false) Long categoryId,
                                 @RequestParam boolean add, Authentication authentication, RedirectAttributes ra) {
        if (categoryId == null) {
            ra.addFlashAttribute("error", "ابتدا یک دسته را انتخاب کنید.");
            return "redirect:/admin/documents";
        }
        boolean fullAdmin = isFullAdmin(authentication);
        User actor = resolveActor(authentication);
        int changed = 0;
        int refused = 0;
        for (Long id : new java.util.LinkedHashSet<>(ids)) {
            try {
                documentService.changeCategory(id, categoryId, add, actor, fullAdmin);
                changed++;
            } catch (Exception e) {
                refused++;
                log.warn("Document category could not be changed: documentId={}, categoryId={}, reason={}", id, categoryId, e.getMessage());
            }
        }
        if (changed > 0) ra.addFlashAttribute("success", "دستهٔ " + changed + " سند ثبت شد.");
        if (refused > 0) {
            ra.addFlashAttribute("error", refused + " سند تغییر نکرد. سند عمومی یا مشترک با چت‌بات‌های دیگر را فقط مدیر کل دسته‌بندی می‌کند.");
        }
        return "redirect:/admin/documents";
    }

    /** Categories of the whole organization. Everybody who manages documents may add one. */
    @GetMapping("/categories")
    public String categoriesPage(Authentication authentication, Model model) {
        model.addAttribute("categories", accessService.categories());
        model.addAttribute("mayChange", canManageCategories(authentication));
        return "admin/document-categories";
    }

    /** Renaming and deleting change the access of users in every chatbot, so they need admin/category permission. */
    @PostMapping("/categories/save")
    public String saveCategory(@RequestParam(required = false) Long id, @RequestParam String name,
                               Authentication authentication, RedirectAttributes ra) {
        if (id != null && !canManageCategories(authentication)) throw new AccessDeniedException("Administrator required");
        try {
            accessService.saveCategory(id, name);
            ra.addFlashAttribute("success", "دسته ذخیره شد.");
        } catch (IllegalArgumentException e) {
            ra.addFlashAttribute("error", e.getMessage());
        }
        return "redirect:/admin/documents/categories";
    }

    @PostMapping("/categories/{id}/delete")
    public String deleteCategory(@PathVariable long id, Authentication authentication, RedirectAttributes ra) {
        if (!canManageCategories(authentication)) throw new AccessDeniedException("Administrator required");
        try {
            accessService.deleteCategory(id);
            ra.addFlashAttribute("success", "دسته حذف شد.");
        } catch (IllegalArgumentException | IllegalStateException e) {
            ra.addFlashAttribute("error", e.getMessage());
        }
        return "redirect:/admin/documents/categories";
    }

    private boolean canManageCategories(Authentication authentication) {
        return canEditCatalog(authentication) || (authentication != null && authentication.getAuthorities().stream()
                .anyMatch(a -> "PERM_ADMIN_MANAGE_CATEGORIES".equals(a.getAuthority())
                        || "PERM_ADMIN_MANAGE_ACCESS".equals(a.getAuthority())));
    }

    /** Enforce the same document access checks for pause, resume and priority changes. */
    @PostMapping("/{id}/job")
    public String controlJob(@PathVariable Long id, @RequestParam String action, Authentication auth,
                             RedirectAttributes redirect) {
        try {
            boolean changed = documentService.controlJob(id, action,resolveActor(auth),isFullAdmin(auth));
            redirect.addFlashAttribute(changed ? "success" : "error",
                    changed ? "تغییر وضعیت صف ثبت شد." : "این عملیات در وضعیت فعلی سند مجاز نیست.");
        } catch (com.hnp.privatechatbot.repository.DocumentJobRepository.Revoked missing) {
            redirect.addFlashAttribute("error","سند دیگر وجود ندارد.");
        } catch (SecurityException denied) {
            throw new AccessDeniedException("Denied document operation",denied);
        }
        return "redirect:/admin/documents";
    }

    /** Apply per-chatbot or global scope to the live vector metadata, plus optional document audience ACL. */
    @PostMapping("/{id}/assign")
    public String updateDocumentAssignments(@PathVariable Long id,
                                            @RequestParam(defaultValue = "false") boolean globalScope,
                                            @RequestParam(required = false) List<Long> chatbotIds,
                                            @RequestParam(defaultValue = "false") boolean withCategories,
                                            @RequestParam(defaultValue = "") List<Long> categoryIds,
                                            @RequestParam(defaultValue = "false") boolean withAudience,
                                            @RequestParam(defaultValue = "false") boolean restrictedAudience,
                                            @RequestParam(defaultValue = "") List<Long> allowedRoleIds,
                                            @RequestParam(defaultValue = "") String allowedUsers,
                                            Authentication authentication,
                                            RedirectAttributes ra) {
        boolean fullAdmin = isFullAdmin(authentication);
        User actor = resolveActor(authentication);
        try {
            List<String> usernames = allowedUsers.isBlank() ? List.of()
                    : List.of(allowedUsers.split("[\\r\\n,،;]+"));
            documentService.updateAssignmentsAtomically(
                    id, globalScope, chatbotIds,
                    withCategories, categoryIds,
                    withAudience && fullAdmin, restrictedAudience, allowedRoleIds, usernames,
                    actor, fullAdmin);
            ra.addFlashAttribute("success", "تخصیص چت‌بات‌ها و محدودهٔ دسترسی سند بروزرسانی شد.");
        } catch (SecurityException e) {
            throw new AccessDeniedException(e.getMessage(), e);
        } catch (Exception e) {
            log.warn("Failed updating assignments for document id={}: {}", id, e.getMessage());
            ra.addFlashAttribute("error", e.getMessage());
        }
        return "redirect:/admin/documents";
    }

    /** Manually triggers background re-extraction and re-embedding for a document. */
    @PostMapping("/{id}/reindex")
    public String reindexDocument(@PathVariable Long id,
                                  Authentication authentication,
                                  RedirectAttributes ra) {
        if (!isFullAdmin(authentication)) {
            throw new AccessDeniedException("بازسازی و امبدینگ مجدد فقط برای مدیر کل مجاز است");
        }
        boolean fullAdmin = isFullAdmin(authentication);
        User actor = resolveActor(authentication);
        try {
            documentService.triggerReindex(id, actor, fullAdmin);
            ra.addFlashAttribute("success", "سند در صف پردازش و امبدینگ مجدد قرار گرفت.");
        } catch (SecurityException e) {
            throw new AccessDeniedException(e.getMessage(), e);
        } catch (Exception e) {
            ra.addFlashAttribute("error", "بازسازی ممکن نیست. وضعیت صف و وجود فایل اصلی را بررسی کنید.");
        }
        return "redirect:/admin/documents";
    }

    /** Deletes a document's vector chunks, physical disk file in {@code data/}, and database row. */
    @PostMapping("/{id}/delete")
    public String deleteDocument(@PathVariable Long id,
                                 Authentication authentication,
                                 RedirectAttributes ra) {
        boolean fullAdmin = isFullAdmin(authentication);
        User actor = resolveActor(authentication);
        try {
            documentService.deleteDocument(id, actor, fullAdmin);
            ra.addFlashAttribute("success", "سند، فایل روی دیسک و تمام قطعات برداری آن از پایگاه دانش حذف شدند.");
        } catch (SecurityException e) {
            throw new AccessDeniedException(e.getMessage(), e);
        } catch (Exception e) {
            log.warn("Error deleting document id={}: {}", id, e.getMessage());
            ra.addFlashAttribute("error", "خطا در حذف سند: " + e.getMessage());
        }
        return "redirect:/admin/documents";
    }

    /** Restrict organization-wide catalog corrections to the system administrator. */
    private boolean canEditCatalog(Authentication auth) {
        return auth != null && auth.getAuthorities().stream().anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()));
    }

    /** Rebuild only unverified metadata. This never re-embeds the underlying files. */
    @PostMapping("/catalog/rebuild")
    public String rebuildCatalog(Authentication authentication, RedirectAttributes redirect) {
        if (!canEditCatalog(authentication)) throw new AccessDeniedException("Administrator required");
        int count = catalog.rebuild(true);
        redirect.addFlashAttribute("success", "تعداد شناسنامه‌های افزوده‌شده به صف " + count);
        return "redirect:/admin/documents";
    }

    /** Queues all authorized native documents for low-priority structured re-chunking and re-embedding (Phase R1.2). */
    @PostMapping("/reindex-all")
    public String reindexAllDocuments(Authentication authentication, RedirectAttributes ra) {
        if (!isFullAdmin(authentication)) {
            throw new AccessDeniedException("بازسازی و امبدینگ مجدد فقط برای مدیر کل مجاز است");
        }
        boolean fullAdmin = isFullAdmin(authentication);
        User actor = resolveActor(authentication);
        int count = documentService.triggerReindexAll(actor, fullAdmin);
        if (fullAdmin && appSettingService != null) {
            appSettingService.recordCurrentEmbeddingFingerprint(actor != null ? actor.getUsername() : "admin");
        }
        ra.addFlashAttribute("success", "تعداد " + count + " سند با اولویت پس‌زمینه برای چانک‌بندی ساختاریافته و امبدینگ مجدد در صف قرار گرفت.");
        return "redirect:/admin/documents";
    }

    /** Save a reviewed entry without mutating source text or embeddings. */
    @PostMapping("/{id}/catalog")
    public String verifyCatalog(@PathVariable Long id, Authentication authentication, RedirectAttributes redirect,
                                @RequestParam(defaultValue = "") List<String> type, @RequestParam String number, @RequestParam String title,
                                @RequestParam String subject, @RequestParam String revision, @RequestParam String location,
                                @RequestParam String summary, @RequestParam String keywords, @RequestParam String attributes) {
        if (!canEditCatalog(authentication)) throw new AccessDeniedException("Administrator required");
        if (type.isEmpty()) {
            redirect.addFlashAttribute("error", "حداقل یک نوع سند را انتخاب کنید.");
            return "redirect:/admin/documents";
        }
        try {
            catalog.verify(id, type, number, title, subject, revision, location, summary, keywords, attributes);
            redirect.addFlashAttribute("success", "شناسنامهٔ سند تأیید شد.");
        } catch (IllegalArgumentException ex) {
            redirect.addFlashAttribute("error", "مقادیر شناسنامه یا قالب ویژگی‌های JSON معتبر نیست.");
        }
        return "redirect:/admin/documents";
    }

    private boolean isFullAdmin(Authentication auth) {
        return auth != null && auth.getAuthorities().stream()
                .anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()));
    }

    private User resolveActor(Authentication auth) {
        if (auth == null || auth.getName() == null) {
            return null;
        }
        return userService.findByUsername(auth.getName());
    }
}
