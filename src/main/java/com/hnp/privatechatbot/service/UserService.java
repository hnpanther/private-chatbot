package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.dto.PageView;
import com.hnp.privatechatbot.dto.UserCreateRequest;
import com.hnp.privatechatbot.entity.Department;
import com.hnp.privatechatbot.entity.OtpMode;
import com.hnp.privatechatbot.entity.Role;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.repository.DepartmentRepository;
import com.hnp.privatechatbot.repository.OtpChallengeRepository;
import com.hnp.privatechatbot.repository.RoleRepository;
import com.hnp.privatechatbot.repository.UserRepository;
import com.hnp.privatechatbot.security.UserPrincipal;
import com.hnp.privatechatbot.util.OtpCryptoUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Manages application users and implements Spring Security's {@link UserDetailsService}
 * for the local database password authentication path.
 *
 * <p>{@link #createUserDetailsFromUser(String)} is the single shared principal factory used by both
 * {@link #loadUserByUsername(String)} (local {@code DaoAuthenticationProvider}) and
 * {@link com.hnp.privatechatbot.security.ActiveDirectoryCustomAuthenticationProvider}, guaranteeing
 * identical authority resolution regardless of which backend authenticated the user.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class UserService implements UserDetailsService {

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    /** Shortest password that a user can choose for the own account. */
    public static final int MIN_PASSWORD_LENGTH = 8;

    /** BCrypt reads at most this many bytes. A Persian letter uses two. */
    private static final int MAX_PASSWORD_BYTES = 72;

    private final UserRepository userRepository;
    private final RoleRepository roleRepository;
    private final DepartmentRepository departmentRepository;
    private final PasswordEncoder passwordEncoder;

    @Autowired(required = false)
    private OtpChallengeRepository otpChallengeRepository;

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

    /**
     * Local-password half of authentication called by {@code DaoAuthenticationProvider}.
     *
     * <p>Enforces the local {@code loginType} gate: accounts restricted to Active Directory only
     * ({@link User#LOGIN_TYPE_AD_ONLY}) are rejected with {@link UsernameNotFoundException} so
     * callers receive the standard generic bad-credentials response without leaking account type.
     */
    @Override
    @Transactional(readOnly = true)
    public UserDetails loadUserByUsername(String username) throws UsernameNotFoundException {
        log.debug("Loading user for local password authentication: username={}", username);
        UserPrincipal details = createUserDetailsFromUser(username);

        if (details.getLoginType() != User.LOGIN_TYPE_ANY
                && details.getLoginType() != User.LOGIN_TYPE_LOCAL_ONLY) {
            log.info("Local password sign-in rejected for Active Directory-only account: username={}", username);
            throw new UsernameNotFoundException("User not found: " + username);
        }

        return details;
    }

    /**
     * Builds the shared {@link UserPrincipal} for a username from the database.
     * Used by both local password login and Active Directory post-bind authorization.
     *
     * @throws UsernameNotFoundException if no local user record matches the username
     */
    @Transactional(readOnly = true)
    public UserPrincipal createUserDetailsFromUser(String username) throws UsernameNotFoundException {
        User user = lookupByUsername(username)
                .orElseThrow(() -> {
                    log.warn("User lookup failed — account not found: username={}", username);
                    return new UsernameNotFoundException("User not found: " + username);
                });
        UserPrincipal principal = principalOf(user);
        log.debug("Principal built: username={}, enabled={}, loginType={}, roles={}",
                user.getUsername(), user.isEnabled(), user.getLoginType(), principal.getAuthorities());
        return principal;
    }

    /** The present state of a signed-in account, or empty when it was deleted. Runs with every request. */
    @Transactional(readOnly = true)
    public Optional<UserPrincipal> currentPrincipal(Long userId) {
        return userRepository.findById(userId).map(this::principalOf);
    }

    private UserPrincipal principalOf(User user) {
        List<SimpleGrantedAuthority> authorities = new java.util.ArrayList<>();
        for (Role role : user.getRoles()) {
            authorities.add(new SimpleGrantedAuthority(role.getName()));
            if (role.getPermissions() != null) {
                for (var perm : role.getPermissions()) {
                    authorities.add(new SimpleGrantedAuthority(perm.authority()));
                }
            }
        }
        if (chatbotDelegationService != null) {
            for (String botAuth : chatbotDelegationService.resolveGrantedAuthorities(user)) {
                authorities.add(new SimpleGrantedAuthority(botAuth));
            }
        }

        return new UserPrincipal(
                user.getId(),
                user.getUsername(),
                user.getPassword(),
                user.isEnabled(),
                user.getLoginType(),
                authorities
        );
    }

    /**
     * Retrieves the full {@link User} entity by username for controllers after authentication.
     */
    @Transactional(readOnly = true)
    public User findByUsername(String username) {
        log.debug("Finding user entity: username={}", username);
        return lookupByUsername(username)
                .orElseThrow(() -> new UsernameNotFoundException("User not found: " + username));
    }

    /**
     * Creates a new user from admin form data.
     * For Active Directory-only users ({@code loginType == 2}) without a supplied password,
     * generates a random 256-bit placeholder secret before BCrypt hashing.
     */
    @Transactional
    public User createUser(UserCreateRequest req) {
        int loginType = normalizeLoginType(req.getLoginType());
        OtpMode otpMode = normalizeOtpMode(req.getOtpMode(), loginType);
        String normalizedMobile = OtpCryptoUtil.normalizeMobile(req.getMobile());
        validateMobileForOtp(normalizedMobile, otpMode, null);

        log.info("Creating user: username={}, fullName={}, loginType={}, otpMode={}",
                req.getUsername(), req.getFullName(), loginType, otpMode);

        if (userRepository.existsByUsername(req.getUsername())
                || userRepository.existsByUsernameIgnoreCase(req.getUsername())) {
            log.warn("Create user failed — username already exists: {}", req.getUsername());
            throw new IllegalArgumentException("Username already in use: " + req.getUsername());
        }

        String rawPassword = req.getPassword();
        if (rawPassword == null || rawPassword.isBlank()) {
            if (loginType != User.LOGIN_TYPE_AD_ONLY && otpMode != OtpMode.ONLY) {
                throw new IllegalArgumentException("Password is required for local authentication accounts");
            }
            rawPassword = generateRandomPlaceholderSecret();
        }

        User user = new User();
        user.setUsername(req.getUsername().trim());
        user.setPassword(passwordEncoder.encode(rawPassword));
        user.setFullName(req.getFullName());
        user.setEmail(req.getEmail());
        user.setMobile(normalizedMobile);
        user.setLoginType(loginType);
        user.setOtpMode(otpMode);
        user.setDailyTokenLimit(normalizeTokenLimit(req.getDailyTokenLimit()));
        user.setMonthlyTokenLimit(normalizeTokenLimit(req.getMonthlyTokenLimit()));

        if (req.getRoleIds() != null && !req.getRoleIds().isEmpty()) {
            Set<Role> roles = req.getRoleIds().stream()
                    .map(id -> roleRepository.findById(id).orElseThrow())
                    .collect(Collectors.toSet());
            user.setRoles(roles);
            log.debug("Assigned roles {} to new user {}", req.getRoleIds(), req.getUsername());
        }

        if (req.getDepartmentIds() != null && !req.getDepartmentIds().isEmpty()) {
            Set<Department> departments = req.getDepartmentIds().stream()
                    .map(id -> departmentRepository.findById(id).orElseThrow())
                    .collect(Collectors.toSet());
            user.setDepartments(departments);
            log.debug("Assigned departments {} to new user {}", req.getDepartmentIds(), req.getUsername());
        }

        User saved = userRepository.save(user);
        log.info("User created successfully: id={}, username={}, loginType={}",
                saved.getId(), saved.getUsername(), saved.getLoginType());
        return saved;
    }

    /**
     * Updates display name, email, loginType, optional password, roles, and departments of an existing user.
     */
    @Transactional
    public User updateUser(Long userId, UserCreateRequest req) {
        log.info("Updating user: id={}", userId);
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new IllegalArgumentException("User not found: " + userId));

        String previousMobile = user.getMobile();
        String previousEmail = user.getEmail();

        user.setFullName(req.getFullName());
        user.setEmail(req.getEmail());
        user.setDailyTokenLimit(normalizeTokenLimit(req.getDailyTokenLimit()));
        user.setMonthlyTokenLimit(normalizeTokenLimit(req.getMonthlyTokenLimit()));

        int effectiveLoginType = req.getLoginType() != null
                ? normalizeLoginType(req.getLoginType())
                : user.getLoginType();
        user.setLoginType(effectiveLoginType);

        OtpMode effectiveOtpMode = req.getOtpMode() != null
                ? normalizeOtpMode(req.getOtpMode(), effectiveLoginType)
                : normalizeOtpMode(user.getOtpMode(), effectiveLoginType);
        String normalizedMobile = OtpCryptoUtil.normalizeMobile(req.getMobile());
        validateMobileForOtp(normalizedMobile, effectiveOtpMode, user.getId());
        user.setMobile(normalizedMobile);
        user.setOtpMode(effectiveOtpMode);

        // Changing a user's OTP contact cancels any outstanding verification codes immediately.
        if (otpChallengeRepository != null
                && (!java.util.Objects.equals(previousMobile, normalizedMobile)
                || !java.util.Objects.equals(previousEmail, req.getEmail()))) {
            otpChallengeRepository.cancelActiveByUserId(user.getId());
        }

        if (req.getPassword() != null && !req.getPassword().isBlank()) {
            user.setPassword(passwordEncoder.encode(req.getPassword()));
            log.info("Password changed for user id={}", userId);
        }

        // Always replace roles and departments so unchecking all boxes clears them.
        Set<Long> roleIds = req.getRoleIds() != null ? req.getRoleIds() : Set.of();
        user.setRoles(roleIds.stream()
                .map(id -> roleRepository.findById(id).orElseThrow())
                .collect(Collectors.toSet()));
        log.debug("Roles updated for user id={}: {}", userId, roleIds);

        Set<Long> deptIds = req.getDepartmentIds() != null ? req.getDepartmentIds() : Set.of();
        user.setDepartments(deptIds.stream()
                .map(id -> departmentRepository.findById(id).orElseThrow())
                .collect(Collectors.toSet()));
        log.debug("Departments updated for user id={}: {}", userId, deptIds);

        User saved = userRepository.save(user);
        log.info("User updated: id={}, username={}, loginType={}",
                saved.getId(), saved.getUsername(), saved.getLoginType());
        return saved;
    }

    /**
     * Changes the local password of the signed-in user.
     *
     * @return the new principal, so the caller can keep the current session
     * @throws BadCredentialsException  when {@code current} is wrong
     * @throws IllegalArgumentException with a Persian explanation when the new password is not accepted
     */
    @Transactional
    public UserPrincipal changeOwnPassword(String username, String current, String replacement) {
        User user = lookupByUsername(username)
                .orElseThrow(() -> new UsernameNotFoundException("User not found: " + username));
        if (user.getLoginType() == User.LOGIN_TYPE_AD_ONLY) {
            throw new IllegalArgumentException("رمز این حساب در دامنهٔ سازمان نگهداری می‌شود و از اینجا تغییر نمی‌کند.");
        }
        if (!passwordEncoder.matches(current, user.getPassword())) {
            log.warn("Password change refused, wrong current password: username={}", user.getUsername());
            throw new BadCredentialsException("Wrong current password");
        }
        if (replacement.isBlank() || replacement.length() < MIN_PASSWORD_LENGTH) {
            throw new IllegalArgumentException("رمز جدید باید حداقل " + MIN_PASSWORD_LENGTH + " نویسه باشد.");
        }
        if (replacement.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > MAX_PASSWORD_BYTES) {
            throw new IllegalArgumentException("رمز جدید بیش از اندازه بلند است.");
        }
        if (replacement.equals(current) || replacement.equalsIgnoreCase(user.getUsername())) {
            throw new IllegalArgumentException("رمز جدید نباید با رمز فعلی یا نام کاربری یکی باشد.");
        }
        user.setPassword(passwordEncoder.encode(replacement));
        userRepository.save(user);
        log.info("Password changed by its owner: username={}", user.getUsername());
        return principalOf(user);
    }

    /** Updates only the allowed authentication mechanism ({@code loginType}) of an existing user. */
    @Transactional
    public void changeLoginType(Long userId, int loginType) {
        int normalized = normalizeLoginType(loginType);
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new IllegalArgumentException("User not found: " + userId));
        int previous = user.getLoginType();
        user.setLoginType(normalized);
        userRepository.save(user);
        log.info("Changed loginType for user id={} ({}) from {} to {}",
                userId, user.getUsername(), previous, normalized);
    }

    /** Toggles the enabled/disabled state of a user account. */
    @Transactional
    public void toggleUserEnabled(Long userId) {
        log.info("Toggling enabled state for user id={}", userId);
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new IllegalArgumentException("User not found: " + userId));
        user.setEnabled(!user.isEnabled());
        userRepository.save(user);
        log.info("User id={} is now enabled={}", userId, user.isEnabled());
    }

    /**
     * Deletes an account that was never used. Accounts with conversations, files or audit entries can only be
     * disabled, so those records keep their owner.
     *
     * @param actorName administrator who asked for it. Nobody can delete the own account, and only a full
     *                  administrator can delete another one.
     */
    @Transactional
    public void deleteUser(Long userId, String actorName) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new IllegalArgumentException("کاربر پیدا نشد."));
        if (user.getUsername().equalsIgnoreCase(actorName)) {
            throw new IllegalStateException("حساب کاربری خودتان را نمی‌توانید حذف کنید.");
        }
        if (user.hasRole("ROLE_ADMIN") && !findByUsername(actorName).hasRole("ROLE_ADMIN")) {
            throw new IllegalStateException("حذف مدیر کل فقط برای مدیر کل مجاز است.");
        }
        if (recordUsage != null) {
            recordUsage.requireUnusedUser(userId, user.getUsername());
        }
        try {
            userRepository.delete(user);
            userRepository.flush();
        } catch (org.springframework.dao.DataIntegrityViolationException ex) {
            throw RecordUsage.refusedByDatabase(ex);
        }
        log.info("User deleted: id={}, username={}, by={}", userId, user.getUsername(), actorName);
    }

    @Transactional(readOnly = true)
    public List<User> findAll() {
        log.debug("Fetching all users");
        return userRepository.findAll();
    }

    /** One page of accounts for the admin list. A null state lists enabled and disabled accounts. */
    @Transactional(readOnly = true)
    public PageView<User> search(String q, Boolean enabled, int page) {
        return PageView.load(q, page, pageable -> userRepository.search(q, enabled, pageable));
    }

    // ── Private Helpers ──────────────────────────────────────────────────────

    private Optional<User> lookupByUsername(String username) {
        if (username == null || username.isBlank()) {
            return Optional.empty();
        }
        return userRepository.findByUsername(username)
                .or(() -> userRepository.findByUsernameIgnoreCase(username.trim()));
    }

    private int normalizeLoginType(Integer candidate) {
        if (candidate == null) {
            return User.LOGIN_TYPE_ANY;
        }
        if (candidate != User.LOGIN_TYPE_ANY
                && candidate != User.LOGIN_TYPE_LOCAL_ONLY
                && candidate != User.LOGIN_TYPE_AD_ONLY) {
            throw new IllegalArgumentException("Invalid loginType: " + candidate);
        }
        return candidate;
    }

    private static OtpMode normalizeOtpMode(OtpMode mode, int loginType) {
        OtpMode resolved = mode == null ? OtpMode.NONE : mode;
        if (loginType == User.LOGIN_TYPE_AD_ONLY && resolved == OtpMode.ONLY) {
            throw new IllegalArgumentException("ورود فقط با شماره همراه برای حساب‌های فقط Active Directory مجاز نیست");
        }
        return resolved;
    }

    private void validateMobileForOtp(String normalizedMobile, OtpMode otpMode, Long currentUserId) {
        if (otpMode != OtpMode.NONE && (normalizedMobile == null || normalizedMobile.isBlank())) {
            throw new IllegalArgumentException("برای فعال‌سازی ورود با کد یک‌بارمصرف (OTP)، ثبت شماره تلفن همراه الزامی است");
        }
        if (normalizedMobile != null && !normalizedMobile.isBlank()) {
            List<User> existing = userRepository.findByMobile(normalizedMobile);
            boolean conflict = existing.stream()
                    .anyMatch(other -> currentUserId == null || !other.getId().equals(currentUserId));
            if (conflict) {
                throw new IllegalArgumentException("این شماره تلفن همراه قبلاً برای کاربر دیگری ثبت شده است");
            }
        }
    }

    private Long normalizeTokenLimit(Long raw) {
        if (raw == null || raw == 0L) {
            return null;
        }
        return raw < 0L ? -1L : raw;
    }

    private String generateRandomPlaceholderSecret() {
        byte[] bytes = new byte[32];
        SECURE_RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
