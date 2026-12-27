package com.hnp.privatechatbot.config;

import com.hnp.privatechatbot.entity.FixedRole;
import com.hnp.privatechatbot.entity.Role;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.repository.RoleRepository;
import com.hnp.privatechatbot.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.CommandLineRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashSet;
import java.util.Set;

/**
 * Seeds and synchronizes the three mandatory built-in groups ({@link FixedRole}) and the
 * default administrator account on application startup.
 *
 * <p>Follows {@code file-management}'s idempotent bootstrap pattern: on every start, the three
 * built-in roles ({@code ROLE_ADMIN}, {@code ROLE_DEPT_ADMIN}, {@code ROLE_USER}) have their
 * canonical permissions and {@code systemRole=true} flag synchronized in the database.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class DataInitializer implements CommandLineRunner {

    private final RoleRepository roleRepository;
    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;

    @Override
    @Transactional
    public void run(String... args) {
        log.debug("DataInitializer: synchronizing FixedRole groups and default admin account");

        Role adminRole = syncFixedRole(FixedRole.ROLE_ADMIN);
        syncFixedRole(FixedRole.ROLE_DEPT_ADMIN);
        syncFixedRole(FixedRole.ROLE_USER);

        if (!userRepository.existsByUsername("admin")) {
            User admin = new User();
            admin.setUsername("admin");
            admin.setPassword(passwordEncoder.encode("admin123"));
            admin.setFullName("System Administrator");
            admin.setEmail("admin@company.local");
            admin.setRoles(Set.of(adminRole));
            userRepository.save(admin);
            log.warn("Default admin account created — username: admin  password: admin123 — change this in production!");
        } else {
            log.debug("Admin account already exists, skipping seed");
        }
    }

    private Role syncFixedRole(FixedRole fixed) {
        Role role = roleRepository.findByName(fixed.name())
                .orElseGet(() -> {
                    log.info("Creating built-in group: {}", fixed.name());
                    return new Role(fixed.name(), fixed.getDescriptionFa());
                });
        role.setSystemRole(true);
        role.setDisplayName(fixed.getDisplayNameFa());
        if (role.getDescription() == null || role.getDescription().isBlank()
                || "System administrator".equals(role.getDescription())
                || "Regular user".equals(role.getDescription())
                || "Department administrator".equals(role.getDescription())) {
            role.setDescription(fixed.getDescriptionFa());
        }
        role.setPermissions(new HashSet<>(fixed.getPermissions()));
        return roleRepository.save(role);
    }
}
