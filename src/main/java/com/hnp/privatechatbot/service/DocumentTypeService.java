package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.repository.DocumentTypeRepository;
import com.hnp.privatechatbot.repository.DocumentTypeRepository.DocumentType;
import com.hnp.privatechatbot.util.TextSearch;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Adds, renames and deletes document types. A type that is in use is never deleted. */
@Service
@RequiredArgsConstructor
@Slf4j
public class DocumentTypeService {

    /** Used when no other type fits, so it always exists. */
    public static final String GENERAL = "OTHER";
    private static final int MAX_NAME = 100;

    private final DocumentTypeRepository types;

    public List<DocumentType> findAll() {
        return types.findAll();
    }

    /** Type names by code, in display order. */
    public Map<String, String> names() {
        Map<String, String> names = new LinkedHashMap<>();
        types.findAll().forEach(type -> names.put(type.code(), type.name()));
        return names;
    }

    /** Creates a type when the code is blank, and renames the existing one otherwise. */
    public void save(String code, String name) {
        String title = name == null ? "" : name.strip().replaceAll("\\s+", " ");
        String normalized = TextSearch.compact(title);
        if (title.length() > MAX_NAME || normalized.length() < 2) {
            throw new IllegalArgumentException("نام نوع سند باید بین ۲ تا ۱۰۰ نویسه باشد.");
        }
        requireNotGeneral(code);
        try {
            if (code == null || code.isBlank()) {
                String created = "T_" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
                types.insert(created, title, normalized);
                log.info("Document type created: code={}", created);
            } else if (types.rename(code, title, normalized) == 0) {
                throw new IllegalArgumentException("این نوع سند پیدا نشد.");
            }
        } catch (DuplicateKeyException ex) {
            throw new IllegalArgumentException("نوع سند دیگری با همین نام وجود دارد.", ex);
        }
    }

    /** The documents of a type are never changed or deleted together with it. */
    public void delete(String code) {
        requireNotGeneral(code);
        DocumentType type = types.findAll().stream().filter(t -> t.code().equals(code)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("این نوع سند پیدا نشد."));
        if (type.documents() > 0) {
            throw inUse(type.name(), type.documents() + " سند");
        }
        try {
            types.delete(code);
        } catch (DataIntegrityViolationException ex) {
            // A document received the type after the check above.
            throw inUse(type.name(), "سند");
        }
        log.info("Document type deleted: code={}", code);
    }

    private static IllegalStateException inUse(String name, String usage) {
        return new IllegalStateException("«" + name + "» استفاده شده و قابل حذف نیست. اطلاعات مرتبط: " + usage
                + ". ابتدا نوع این اسناد را در شناسنامه تغییر دهید.");
    }

    private static void requireNotGeneral(String code) {
        if (GENERAL.equals(code)) {
            throw new IllegalArgumentException("نوع عمومی «سند» قابل تغییر یا حذف نیست.");
        }
    }
}
