package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.entity.Department;
import com.hnp.privatechatbot.entity.PromptTemplate;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.repository.PromptTemplateRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.*;

/**
 * Manages the Phase 12 organizational slash-command prompt library ({@code /command}).
 */
@Service
@RequiredArgsConstructor
public class PromptTemplateService {

    /** Lightweight DTO returned to the chat workspace autocomplete popup. */
    public record PromptItem(Long id, String slashKey, String title, String description, String body) {}

    private final PromptTemplateRepository repository;

    @Transactional(readOnly = true)
    public List<PromptTemplate> listAll() {
        return repository.findAllByOrderBySlashKeyAsc();
    }

    /** Returns enabled prompts visible for {@code bot} and {@code user}. */
    @Transactional(readOnly = true)
    public List<PromptItem> listAvailableForChat(User user, ChatBot bot) {
        Long botId = bot != null ? bot.getId() : null;
        Long botDeptId = bot != null && bot.getDepartment() != null ? bot.getDepartment().getId() : null;
        Set<Long> userDeptIds = new HashSet<>();
        if (user != null && user.getDepartments() != null) {
            for (Department d : user.getDepartments()) {
                if (d.getId() != null) userDeptIds.add(d.getId());
            }
        }
        return repository.findByEnabledTrueOrderBySlashKeyAsc().stream()
                .filter(p -> p.getChatbotId() == null || p.getChatbotId().equals(botId))
                .filter(p -> p.getDepartmentId() == null
                        || p.getDepartmentId().equals(botDeptId)
                        || userDeptIds.contains(p.getDepartmentId()))
                .map(p -> new PromptItem(p.getId(), p.getSlashKey(), p.getTitle(),
                        p.getDescription() != null ? p.getDescription() : "", p.getBody()))
                .toList();
    }

    @Transactional
    public PromptTemplate save(PromptTemplate incoming, String actor) {
        String key = normalizeKey(incoming.getSlashKey());
        if (key.isEmpty()) {
            throw new IllegalArgumentException("کلید دستور اسلش الزامی است (فقط حروف، عدد، خط تیره یا زیرخط).");
        }
        if (incoming.getTitle() == null || incoming.getTitle().isBlank()) {
            throw new IllegalArgumentException("عنوان پرامپت الزامی است.");
        }
        if (incoming.getBody() == null || incoming.getBody().isBlank()) {
            throw new IllegalArgumentException("متن پرامپت نمی‌تواند خالی باشد.");
        }

        repository.findBySlashKeyIgnoreCase(key).ifPresent(existing -> {
            if (incoming.getId() == null || !existing.getId().equals(incoming.getId())) {
                throw new IllegalArgumentException("دستور اسلش تکراری است: /" + key);
            }
        });

        PromptTemplate target = incoming.getId() != null
                ? repository.findById(incoming.getId())
                        .orElseThrow(() -> new IllegalArgumentException("پرامپت یافت نشد."))
                : new PromptTemplate();

        target.setSlashKey(key);
        target.setTitle(incoming.getTitle().trim());
        target.setDescription(incoming.getDescription() != null && !incoming.getDescription().isBlank()
                ? incoming.getDescription().trim() : null);
        target.setBody(incoming.getBody().trim());
        target.setChatbotId(incoming.getChatbotId());
        target.setDepartmentId(incoming.getDepartmentId());
        target.setEnabled(incoming.isEnabled());
        if (target.getId() == null) {
            target.setCreatedBy(actor);
            target.setCreatedAt(LocalDateTime.now());
        }
        target.setUpdatedAt(LocalDateTime.now());
        return repository.save(target);
    }

    @Transactional
    public void toggleEnabled(Long id) {
        PromptTemplate p = repository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("پرامپت یافت نشد."));
        p.setEnabled(!p.isEnabled());
        repository.save(p);
    }

    @Transactional
    public void delete(Long id) {
        repository.deleteById(id);
    }

    /** Seeds a starter collection of practical Persian enterprise slash commands (idempotent). */
    @Transactional
    public int installStarterPrompts(String actor) {
        List<PromptTemplate> presets = List.of(
                preset("خلاصه", "خلاصه‌سازی مدیریتی", "تبدیل متن یا سند به خلاصهٔ اجرایی ساختاریافته",
                        "متن یا سند زیر را در قالب یک خلاصهٔ اجرایی کوتاه (حداکثر ۵ نکتهٔ کلیدی و بولت‌پوینت) جمع‌بندی کن:\n"),
                preset("نامه_اداری", "نگارش نامه رسمی اداری", "تهیه پیش‌نویس مکاتبه اداری با لحن رسمی سازمانی",
                        "یک نامه رسمی اداری با ساختار استاندارد (موضوع، مقدمه، شرح درخواست و جمع‌بندی) در خصوص موضوع زیر بنویس:\n"),
                preset("مقایسه", "جدول مقایسه گزینه‌ها", "مقایسه چند بند، آیین‌نامه یا گزینه در قالب جدول",
                        "موارد زیر را از نظر مزایا، محدودیت‌ها، ریسک و پیشنهاد اجرایی در یک جدول ساختاریافته مقایسه کن:\n"),
                preset("اقدامات", "استخراج فهرست اقدامات", "استخراج کارها، مسئولین و مهلت‌ها از صورتجلسه",
                        "از متن یا صورتجلسه زیر فهرست اقدامات اجرایی را شامل «شرح اقدام»، «واحد/مسئول» و «مهلت» در قالب جدول استخراج کن:\n")
        );
        int added = 0;
        for (PromptTemplate p : presets) {
            if (repository.findBySlashKeyIgnoreCase(p.getSlashKey()).isEmpty()) {
                p.setCreatedBy(actor);
                repository.save(p);
                added++;
            }
        }
        return added;
    }

    private static PromptTemplate preset(String key, String title, String desc, String body) {
        PromptTemplate p = new PromptTemplate();
        p.setSlashKey(key);
        p.setTitle(title);
        p.setDescription(desc);
        p.setBody(body);
        p.setEnabled(true);
        return p;
    }

    private static String normalizeKey(String raw) {
        if (raw == null) return "";
        String trimmed = raw.trim();
        while (trimmed.startsWith("/")) trimmed = trimmed.substring(1).trim();
        trimmed = trimmed.replaceAll("\\s+", "_").replaceAll("[^\\p{L}\\p{Nd}_-]", "");
        return trimmed.length() > 60 ? trimmed.substring(0, 60) : trimmed;
    }
}
