package com.hnp.privatechatbot.controller;

import com.hnp.privatechatbot.entity.ChatAttachment;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.service.ChatAttachmentService;
import com.hnp.privatechatbot.service.UserService;
import com.hnp.privatechatbot.storage.StorageUnavailableException;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * Authenticated private-file API. Paths stay on disk; responses never include a storage key.
 */
@RestController
@RequestMapping("/api/chat/attachments")
@RequiredArgsConstructor
public class ChatAttachmentController {

    private final ChatAttachmentService attachments;
    private final UserService userService;

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<?> upload(@RequestParam Long chatbotId,
                                    @RequestParam(required = false) Long sessionId,
                                    @RequestParam String draftKey,
                                    @RequestParam("file") MultipartFile file,
                                    @AuthenticationPrincipal UserDetails principal) {
        User user = userService.findByUsername(principal.getUsername());
        try {
            return ResponseEntity.accepted().body(view(attachments.upload(user, chatbotId, sessionId, draftKey, file)));
        } catch (StorageUnavailableException ex) {
            return storageDown();
        } catch (SecurityException ex) {
            return ResponseEntity.status(403).body(Map.of("errorMessage", ex.getMessage()));
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(Map.of("errorMessage", ex.getMessage()));
        }
    }

    @GetMapping
    public ResponseEntity<?> list(@RequestParam Long chatbotId,
                                  @RequestParam(required = false) Long sessionId,
                                  @RequestParam(required = false) String draftKey,
                                  @AuthenticationPrincipal UserDetails principal) {
        User user = userService.findByUsername(principal.getUsername());
        try {
            List<Map<String, Object>> rows = attachments.list(user, chatbotId, sessionId, draftKey).stream()
                    .map(this::view)
                    .toList();
            return ResponseEntity.ok(Map.of("files", rows));
        } catch (SecurityException ex) {
            return ResponseEntity.status(403).body(Map.of("errorMessage", ex.getMessage()));
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(Map.of("errorMessage", ex.getMessage()));
        }
    }

    @GetMapping("/{id}/download")
    public ResponseEntity<?> download(@PathVariable String id,
                                      @AuthenticationPrincipal UserDetails principal) {
        User user = userService.findByUsername(principal.getUsername());
        ChatAttachmentService.Download file;
        try {
            file = attachments.openDownload(user, id);
        } catch (StorageUnavailableException ex) {
            return storageDown();
        } catch (SecurityException ex) {
            return ResponseEntity.status(403).body(Map.of("errorMessage", ex.getMessage()));
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(Map.of("errorMessage", ex.getMessage()));
        }
        StreamingResponseBody body = output -> {
            try (var in = file.body()) {
                in.transferTo(output);
            }
        };
        ContentDisposition disposition = ContentDisposition.attachment()
                .filename(file.filename(), StandardCharsets.UTF_8)
                .build();
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(file.mediaType()))
                .contentLength(file.sizeBytes())
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
                .header("X-Content-Type-Options", "nosniff")
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .body(body);
    }

    @GetMapping("/{id}/thumbnail")
    public ResponseEntity<?> thumbnail(@PathVariable String id,
                                       @AuthenticationPrincipal UserDetails principal) {
        User user = userService.findByUsername(principal.getUsername());
        try {
            ChatAttachmentService.Download file = attachments.openThumbnail(user, id);
            return ResponseEntity.ok()
                    .contentType(MediaType.IMAGE_PNG)
                    .contentLength(file.sizeBytes())
                    .header("X-Content-Type-Options", "nosniff")
                    .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                    .body((StreamingResponseBody) output -> {
                        try (var in = file.body()) {
                            in.transferTo(output);
                        }
                    });
        } catch (StorageUnavailableException ex) {
            return storageDown();
        } catch (SecurityException ex) {
            return ResponseEntity.status(403).body(Map.of("errorMessage", ex.getMessage()));
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(Map.of("errorMessage", ex.getMessage()));
        }
    }

    @GetMapping("/{id}/ocr")
    public ResponseEntity<?> ocr(@PathVariable String id,
                                 @AuthenticationPrincipal UserDetails principal) {
        User user = userService.findByUsername(principal.getUsername());
        try {
            String text = attachments.ocrText(user, id);
            return ResponseEntity.ok()
                    .contentType(new MediaType("text", "plain", StandardCharsets.UTF_8))
                    .header("X-Content-Type-Options", "nosniff")
                    .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                    .body(text);
        } catch (SecurityException ex) {
            return ResponseEntity.status(403).body(Map.of("errorMessage", ex.getMessage()));
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(Map.of("errorMessage", ex.getMessage()));
        }
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<?> delete(@PathVariable String id,
                                    @AuthenticationPrincipal UserDetails principal) {
        User user = userService.findByUsername(principal.getUsername());
        try {
            attachments.delete(user, id);
            return ResponseEntity.noContent().build();
        } catch (SecurityException ex) {
            return ResponseEntity.status(403).body(Map.of("errorMessage", ex.getMessage()));
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(Map.of("errorMessage", ex.getMessage()));
        }
    }

    private static ResponseEntity<Map<String, String>> storageDown() {
        return ResponseEntity.status(503).body(Map.of(
                "errorMessage", "فضای ذخیره‌سازی فایل در دسترس نیست. کمی بعد دوباره تلاش کنید."));
    }

    private Map<String, Object> view(ChatAttachment row) {
        return Map.of(
                "id", row.getId(),
                "name", row.getDisplayName(),
                "sizeBytes", row.getSizeBytes(),
                "format", row.getFormat().name(),
                "state", row.getState().name(),
                "bound", row.getSession() != null
        );
    }
}
