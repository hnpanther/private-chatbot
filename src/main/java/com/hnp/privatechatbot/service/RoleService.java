package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.entity.AttachmentFormat;
import com.hnp.privatechatbot.entity.FixedRole;
import com.hnp.privatechatbot.entity.Permission;
import com.hnp.privatechatbot.entity.Role;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.repository.RoleRepository;
import com.hnp.privatechatbot.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * Manages access groups ({@link Role}), supporting:
 * <ul>
 *   <li>Three immutable built-in templates ({@link FixedRole#ROLE_ADMIN}, {@link FixedRole#ROLE_DEPT_ADMIN},
 *       {@link FixedRole#ROLE_USER}) whose token quotas can still be configured per group.</li>
 *   <li>Cloning / copying any built-in or existing custom group into a new editable group.</li>
 *   <li>Creating, editing, and deleting custom groups with granular {@link Permission} sets and token caps.</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class RoleService {

    private final RoleRepository roleRepository;
    private final UserRepository userRepository;

    private ChatbotDelegationService chatbotDelegationService;

    private RecordUsage recordUsage;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setRecordUsage(RecordUsage recordUsage) {
        this.recordUsage = recordUsage;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setChatbotDelegationService(ChatbotDelegationService chatbotDelegationService) {
        this.chatbotDelegationService = chatbotDelegationService;
    }

    @Transactional(readOnly = true)
    public List<Role> findAll() {
        return roleRepository.findAll();
    }

    /**
     * Clones an existing built-in or custom group into a new custom group carrying all of the
     * source group's effective permissions and token limits, ready for customization.
     */
    @Transactional
    public Role cloneRole(Long sourceRoleId, String newDisplayName, String customCode, String description) {
        Role source = roleRepository.findById(sourceRoleId)
                .orElseThrow(() -> new IllegalArgumentException("گروه مبدا یافت نشد: " + sourceRoleId));
        if (newDisplayName == null || newDisplayName.isBlank()) {
            throw new IllegalArgumentException("عنوان فارسی گروه جدید الزامی است");
        }

        String roleCode = buildUniqueCustomRoleName(customCode, newDisplayName);
        Role copy = new Role();
        copy.setName(roleCode);
        copy.setDisplayName(newDisplayName.trim());
        copy.setDescription(description != null && !description.isBlank()
                ? description.trim()
                : "کپی‌شده از گروه «" + source.getLabel() + "»");
        copy.setSystemRole(false);
        copy.setPermissions(new HashSet<>(source.getEffectivePermissions()));
        copy.setDailyTokenLimit(source.getDailyTokenLimit());
        copy.setMonthlyTokenLimit(source.getMonthlyTokenLimit());
        copy.setAttachmentMaxBytes(source.getAttachmentMaxBytes());
        copy.setAttachmentFormats(source.getAttachmentFormats() == null
                ? new HashSet<>() : new HashSet<>(source.getAttachmentFormats()));

        Role saved = roleRepository.save(copy);
        if (chatbotDelegationService != null) {
            chatbotDelegationService.cloneGrants(sourceRoleId, saved);
        }
        log.info("Cloned group id={} ('{}') -> new custom group id={} ('{}', code={})",
                sourceRoleId, source.getName(), saved.getId(), saved.getDisplayName(), saved.getName());
        return saved;
    }

    /**
     * Creates a new custom group or updates an existing group.
     * For the three built-in {@link FixedRole} groups, their code-defined permissions and names remain
     * locked while their token quota limits and description can be updated.
     */
    @Transactional
    public Role saveRole(Long id,
                         String displayName,
                         String customCode,
                         String description,
                         Collection<Permission> requestedPermissions,
                         Long dailyTokenLimit,
                         Long monthlyTokenLimit,
                         Long attachmentMaxMegabytes,
                         Collection<AttachmentFormat> attachmentFormats) {
        Long normDaily = normalizeLimit(dailyTokenLimit);
        Long normMonthly = normalizeLimit(monthlyTokenLimit);
        Long normAttachment = normalizeAttachmentMegabytes(attachmentMaxMegabytes);

        if (id != null) {
            Role existing = roleRepository.findById(id)
                    .orElseThrow(() -> new IllegalArgumentException("گروه مورد نظر یافت نشد: " + id));
            if (existing.isSystemRole() || FixedRole.isFixed(existing.getName())) {
                // Built-in permissions stay in code. Token caps and the file policy remain editable.
                existing.setDailyTokenLimit(normDaily);
                existing.setMonthlyTokenLimit(normMonthly);
                applyAttachmentPolicy(existing, existing.getEffectivePermissions(), normAttachment, attachmentFormats);
                if (description != null && !description.isBlank()) {
                    existing.setDescription(description.trim());
                }
                return roleRepository.save(existing);
            }

            if (displayName == null || displayName.isBlank()) {
                throw new IllegalArgumentException("عنوان گروه الزامی است");
            }
            existing.setDisplayName(displayName.trim());
            existing.setDescription(description != null ? description.trim() : "");
            Set<Permission> permissions = sanitizePermissions(requestedPermissions);
            existing.setPermissions(permissions);
            existing.setDailyTokenLimit(normDaily);
            existing.setMonthlyTokenLimit(normMonthly);
            applyAttachmentPolicy(existing, permissions, normAttachment, attachmentFormats);
            return roleRepository.save(existing);
        }

        // Create brand-new custom group
        if (displayName == null || displayName.isBlank()) {
            throw new IllegalArgumentException("عنوان گروه الزامی است");
        }
        Role created = new Role();
        created.setName(buildUniqueCustomRoleName(customCode, displayName));
        created.setDisplayName(displayName.trim());
        created.setDescription(description != null ? description.trim() : "");
        created.setSystemRole(false);
        Set<Permission> permissions = sanitizePermissions(requestedPermissions);
        created.setPermissions(permissions);
        created.setDailyTokenLimit(normDaily);
        created.setMonthlyTokenLimit(normMonthly);
        applyAttachmentPolicy(created, permissions, normAttachment, attachmentFormats);

        Role saved = roleRepository.save(created);
        log.info("Created custom group id={}, code={}, displayName='{}', perms={}",
                saved.getId(), saved.getName(), saved.getDisplayName(), saved.getPermissions());
        return saved;
    }

    /** Deletes a custom group (refuses deleting any of the 3 built-in system groups) and groups that still have users. */
    @Transactional
    public void deleteCustomRole(Long roleId) {
        Role role = roleRepository.findById(roleId)
                .orElseThrow(() -> new IllegalArgumentException("گروه مورد نظر یافت نشد: " + roleId));
        if (role.isSystemRole() || FixedRole.isFixed(role.getName())) {
            throw new IllegalStateException("حذف سه گروه پیش‌فرض اصلی سامانه مجاز نیست");
        }

        if (recordUsage != null) {
            recordUsage.requireUnusedRole(roleId, role.getDisplayName() == null ? role.getName() : role.getDisplayName());
        }
        if (chatbotDelegationService != null) {
            chatbotDelegationService.replaceRoleGrants(role, java.util.Collections.emptyList());
        }
        try {
            roleRepository.delete(role);
            roleRepository.flush();
        } catch (org.springframework.dao.DataIntegrityViolationException ex) {
            throw RecordUsage.refusedByDatabase(ex);
        }
        log.info("Deleted custom group id={}, code={}", roleId, role.getName());
    }

    private Set<Permission> sanitizePermissions(Collection<Permission> perms) {
        if (perms == null || perms.isEmpty()) {
            return EnumSet.of(Permission.CHAT_USE);
        }
        Set<Permission> set = EnumSet.copyOf(perms);
        // Any group with chat capabilities implicitly includes base CHAT_USE
        if (set.contains(Permission.CHAT_FEEDBACK)
                || set.contains(Permission.CHAT_VIEW_CITATIONS)
                || set.contains(Permission.CHAT_THINKING_TOGGLE)
                || set.contains(Permission.CHAT_ADVANCED_TOOLS)
                || set.contains(Permission.CHAT_COPY_REPLY)
                || set.contains(Permission.CHAT_COPY_CODE)
                || set.contains(Permission.CHAT_DOWNLOAD_VISUAL)
                || set.contains(Permission.CHAT_ATTACH_FILE)
                || set.contains(Permission.CHAT_DOWNLOAD_ATTACHMENT)
                || set.contains(Permission.CHAT_ATTACH_IMAGE)
                || set.contains(Permission.CHAT_VIEW_IMAGE_THUMBNAIL)
                || set.contains(Permission.CHAT_DOWNLOAD_IMAGE)
                || set.contains(Permission.CHAT_VIEW_OCR_TEXT)
                || set.contains(Permission.CHAT_USE_IMAGE_OCR)
                || set.contains(Permission.CHAT_USE_IMAGE_VISION)) {
            set.add(Permission.CHAT_USE);
        }
        return set;
    }

    /**
     * Stores document formats for the file permission and PNG/JPEG for the image permission.
     * An empty submitted list means every kind that permission allows.
     */
    private static void applyAttachmentPolicy(Role role,
                                              Set<Permission> permissions,
                                              Long maxBytes,
                                              Collection<AttachmentFormat> formats) {
        role.setAttachmentMaxBytes(maxBytes);
        boolean files = permissions != null && permissions.contains(Permission.CHAT_ATTACH_FILE);
        boolean images = permissions != null && permissions.contains(Permission.CHAT_ATTACH_IMAGE);
        if (!files && !images) {
            role.setAttachmentFormats(new HashSet<>());
            return;
        }
        Set<AttachmentFormat> chosen = new HashSet<>();
        if (formats == null || formats.isEmpty()) {
            if (files) {
                chosen.addAll(AttachmentFormat.documents());
            }
            if (images) {
                chosen.add(AttachmentFormat.PNG);
                chosen.add(AttachmentFormat.JPEG);
            }
        } else {
            for (AttachmentFormat format : formats) {
                if (format == null) {
                    continue;
                }
                if (format.isImage() && images) {
                    chosen.add(format);
                } else if (!format.isImage() && files) {
                    chosen.add(format);
                }
            }
        }
        role.setAttachmentFormats(chosen);
    }

    /** Megabytes from the admin form. Null follows the application default and -1 uses the hard ceiling. */
    private static Long normalizeAttachmentMegabytes(Long megabytes) {
        if (megabytes == null || megabytes == 0L) {
            return null;
        }
        if (megabytes < 0L) {
            return -1L;
        }
        if (megabytes > 2048L) {
            throw new IllegalArgumentException("سقف حجم فایل حداکثر ۲۰۴۸ مگابایت است");
        }
        return megabytes * 1024L * 1024L;
    }

    private String buildUniqueCustomRoleName(String rawCode, String fallbackName) {
        String candidate = rawCode != null ? rawCode.trim() : "";
        candidate = candidate.replaceAll("[^A-Za-z0-9_]", "_").toUpperCase(Locale.ROOT);
        candidate = candidate.replaceAll("_+", "_").replaceAll("^_+|_+$", "");
        if (candidate.startsWith("ROLE_")) {
            candidate = candidate.substring(5);
        }
        if (candidate.isBlank()) {
            candidate = "GROUP_" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(Locale.ROOT);
        }
        String full = "ROLE_" + candidate;
        if (FixedRole.isFixed(full) || roleRepository.findByName(full).isPresent()) {
            full = full + "_" + UUID.randomUUID().toString().substring(0, 4).toUpperCase(Locale.ROOT);
        }
        return full.length() <= 80 ? full : full.substring(0, 80);
    }

    private static Long normalizeLimit(Long raw) {
        if (raw == null || raw == 0L) {
            return null;
        }
        if (raw < -1L) {
            throw new IllegalArgumentException("سقف توکن باید عدد مثبت باشد. برای نامحدود فقط مقدار -1 پذیرفته می‌شود.");
        }
        return raw;
    }
}
