package com.hnp.privatechatbot.config;

import com.hnp.privatechatbot.entity.AppSetting;
import com.hnp.privatechatbot.entity.FixedRole;
import com.hnp.privatechatbot.entity.Role;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.repository.AppSettingRepository;
import com.hnp.privatechatbot.repository.RoleRepository;
import com.hnp.privatechatbot.repository.UserRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.HashSet;
import java.util.Set;

/**
 * Seeds and synchronizes the three mandatory built-in groups ({@link FixedRole}) and performs
 * a hardened one-time administrator bootstrap on a brand-new database (A03).
 *
 * <p>Security invariants:
 * <ul>
 *   <li>Once {@link #KEY_BOOTSTRAP_COMPLETED} is recorded in {@code app_settings} — or once any
 *       {@code ROLE_ADMIN} account already exists — startup NEVER recreates the seed admin account,
 *       even if the original account is later renamed or retired.</li>
 *   <li>Never prints passwords to logs. When {@code app.security.bootstrap-admin-password} is blank on
 *       a fresh installation, a cryptographically random one-time password is generated and written
 *       with owner-only permissions ({@code 0600} on POSIX) to {@code <data-dir>/security/initial-admin-password.txt}.</li>
 * </ul>
 */
@Component
@Slf4j
public class DataInitializer implements CommandLineRunner {

    public static final String KEY_BOOTSTRAP_COMPLETED = "security.bootstrap.completed";

    private final RoleRepository roleRepository;
    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final AppSettingRepository appSettingRepository;

    @Value("${app.security.bootstrap-admin-username:admin}")
    private String bootstrapAdminUsername = "admin";

    @Value("${app.security.bootstrap-admin-password:}")
    private String bootstrapAdminPassword = "";

    @Value("${app.storage.data-dir:./data}")
    private String dataDir = "./data";

    @Autowired
    public DataInitializer(RoleRepository roleRepository,
                           UserRepository userRepository,
                           PasswordEncoder passwordEncoder,
                           @Autowired(required = false) AppSettingRepository appSettingRepository) {
        this.roleRepository = roleRepository;
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.appSettingRepository = appSettingRepository;
    }

    /** Backward-compatible constructor for unit tests without AppSettingRepository. */
    public DataInitializer(RoleRepository roleRepository,
                           UserRepository userRepository,
                           PasswordEncoder passwordEncoder) {
        this(roleRepository, userRepository, passwordEncoder, null);
    }

    @Override
    @Transactional
    public void run(String... args) {
        log.debug("DataInitializer: synchronizing FixedRole groups and verifying bootstrap state");

        Role adminRole = syncFixedRole(FixedRole.ROLE_ADMIN);
        syncFixedRole(FixedRole.ROLE_DEPT_ADMIN);
        syncFixedRole(FixedRole.ROLE_USER);

        if (isBootstrapCompleted()) {
            log.debug("Bootstrap marker already recorded; skipping initial admin creation");
            return;
        }

        // If any administrator already exists (e.g. upgraded installation or renamed admin), record marker and stop.
        if (userRepository.existsByRoleName("ROLE_ADMIN") || userRepository.existsByUsernameIgnoreCase(cleanSeedUsername())) {
            markBootstrapCompleted("existing-admin");
            log.debug("Existing administrator detected; bootstrap marker recorded");
            return;
        }

        String seedUsername = cleanSeedUsername();
        String rawPassword;
        Path generatedFile = null;
        if (bootstrapAdminPassword != null && !bootstrapAdminPassword.isBlank()) {
            rawPassword = bootstrapAdminPassword.trim();
        } else {
            rawPassword = generateRandomPassword();
            generatedFile = writeOneTimePasswordFile(seedUsername, rawPassword);
        }

        User admin = new User();
        admin.setUsername(seedUsername);
        admin.setPassword(passwordEncoder.encode(rawPassword));
        admin.setFullName("System Administrator");
        admin.setEmail("admin@company.local");
        admin.setRoles(new HashSet<>(Set.of(adminRole)));
        userRepository.save(admin);
        markBootstrapCompleted("bootstrap");

        if (generatedFile != null) {
            log.warn("Initial administrator '{}' created. One-time bootstrap password written to {} — "
                    + "sign in, change it immediately, and delete that file.",
                    seedUsername, generatedFile.toAbsolutePath());
        } else {
            log.info("Initial administrator '{}' created using configured bootstrap password.", seedUsername);
        }
    }

    private String cleanSeedUsername() {
        String u = bootstrapAdminUsername == null ? "" : bootstrapAdminUsername.trim();
        return u.isEmpty() ? "admin" : u;
    }

    private boolean isBootstrapCompleted() {
        if (appSettingRepository == null) {
            return false;
        }
        return appSettingRepository.findBySettingKey(KEY_BOOTSTRAP_COMPLETED)
                .map(s -> "true".equalsIgnoreCase(s.getSettingValue()))
                .orElse(false);
    }

    private void markBootstrapCompleted(String actor) {
        if (appSettingRepository == null) {
            return;
        }
        AppSetting marker = appSettingRepository.findBySettingKey(KEY_BOOTSTRAP_COMPLETED)
                .orElseGet(() -> new AppSetting(KEY_BOOTSTRAP_COMPLETED, "true"));
        marker.setSettingValue("true");
        marker.setUpdatedBy(actor);
        marker.setUpdatedAt(LocalDateTime.now());
        appSettingRepository.save(marker);
    }

    private static String generateRandomPassword() {
        byte[] bytes = new byte[18];
        new SecureRandom().nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private Path writeOneTimePasswordFile(String username, String password) {
        Path file = Path.of(dataDir == null ? "./data" : dataDir)
                .resolve("security")
                .resolve("initial-admin-password.txt");
        try {
            Files.createDirectories(file.getParent());
            String content = "username=" + username + System.lineSeparator()
                    + "password=" + password + System.lineSeparator()
                    + "# Change this password immediately after first login and delete this file." + System.lineSeparator();
            if (!Files.exists(file) && file.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                Files.createFile(file, PosixFilePermissions.asFileAttribute(
                        PosixFilePermissions.fromString("rw-------")));
            }
            Files.writeString(file, content);
            return file;
        } catch (IOException ex) {
            throw new IllegalStateException(
                    "Unable to persist initial administrator bootstrap password to " + file
                            + ". Set BOOTSTRAP_ADMIN_PASSWORD explicitly before first startup.", ex);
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
