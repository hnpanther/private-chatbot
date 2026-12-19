package com.hnp.privatechatbot.controller;

import com.hnp.privatechatbot.service.AppSettingService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Public product mark used on the login page and in the navigation bar.
 * The file is chosen by an administrator and never comes from a remote URL.
 */
@RestController
@RequiredArgsConstructor
public class BrandController {

    private final AppSettingService settings;

    @GetMapping("/brand/logo")
    public ResponseEntity<byte[]> logo() {
        byte[] bytes = settings.logoBytes();
        if (bytes == null || bytes.length == 0) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok()
                .contentType(MediaType.IMAGE_PNG)
                .cacheControl(CacheControl.noCache())
                .header("X-Content-Type-Options", "nosniff")
                .body(bytes);
    }
}
