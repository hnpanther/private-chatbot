package com.hnp.privatechatbot.service;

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

        Role saved = roleRepository.save(copy);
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
                         Long monthlyTokenLimit) {
        Long normDaily = normalizeLimit(dailyTokenLimit);
        Long normMonthly = normalizeLimit(monthlyTokenLimit);

        if (id != null) {
            Role existing = roleRepository.findById(id)
                    .orElseThrow(() -> new IllegalArgumentException("گروه مورد نظر یافت نشد: " + id));
            if (existing.isSystemRole() || FixedRole.isFixed(existing.getName())) {
                // Built-in fixed group: allow updating token limits (except ROLE_ADMIN remains full admin)
                existing.setDailyTokenLimit(normDaily);
                existing.setMonthlyTokenLimit(normMonthly);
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
            existing.setPermissions(sanitizePermissions(requestedPermissions));
            existing.setDailyTokenLimit(normDaily);
            existing.setMonthlyTokenLimit(normMonthly);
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
        created.setPermissions(sanitizePermissions(requestedPermissions));
        created.setDailyTokenLimit(normDaily);
        created.setMonthlyTokenLimit(normMonthly);

        Role saved = roleRepository.save(created);
        log.info("Created custom group id={}, code={}, displayName='{}', perms={}",
                saved.getId(), saved.getName(), saved.getDisplayName(), saved.getPermissions());
        return saved;
    }

    /** Deletes a custom group (refuses deleting any of the 3 built-in system groups) and detaches it from users. */
    @Transactional
    public void deleteCustomRole(Long roleId) {
        Role role = roleRepository.findById(roleId)
                .orElseThrow(() -> new IllegalArgumentException("گروه مورد نظر یافت نشد: " + roleId));
        if (role.isSystemRole() || FixedRole.isFixed(role.getName())) {
            throw new IllegalStateException("حذف سه گروه پیش‌فرض اصلی سامانه مجاز نیست");
        }

        for (User user : userRepository.findAll()) {
            if (user.getRoles() != null && user.getRoles().removeIf(r -> r.getId().equals(roleId))) {
                userRepository.save(user);
            }
        }
        roleRepository.delete(role);
        log.info("Deleted custom group id={}, code={}", roleId, role.getName());
    }

    private Set<Permission> sanitizePermissions(Collection<Permission> perms) {
        if (perms == null || perms.isEmpty()) {
            return EnumSet.of(Permission.CHAT_USE);
        }
        Set<Permission> set = EnumSet.copyOf(perms);
        // Any group with chat capabilities implicitly includes base CHAT_USE
        if (set.contains(Permission.CHAT_VIEW_CITATIONS)
                || set.contains(Permission.CHAT_THINKING_TOGGLE)
                || set.contains(Permission.CHAT_ADVANCED_TOOLS)) {
            set.add(Permission.CHAT_USE);
        }
        return set;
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
        return raw < 0L ? -1L : raw;
    }
}
