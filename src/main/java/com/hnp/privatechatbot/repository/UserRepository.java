package com.hnp.privatechatbot.repository;

import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.util.TextSearch;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;

import java.util.Optional;

/** Data access for {@link User} entities. */
public interface UserRepository extends JpaRepository<User, Long>, JpaSpecificationExecutor<User> {

    Optional<User> findByUsername(String username);

    /** Case-insensitive lookup used when resolving Active Directory principals against local accounts. */
    Optional<User> findByUsernameIgnoreCase(String username);

    /** Used at registration time to prevent duplicate usernames. */
    boolean existsByUsername(String username);

    /** Case-insensitive duplicate check so 'Ali' and 'ali' cannot coexist as separate accounts. */
    boolean existsByUsernameIgnoreCase(String username);

    /** Finds all accounts matching a normalized mobile number (used to enforce unambiguous mobile-OTP login). */
    java.util.List<User> findByMobile(String mobile);

    /** Case-insensitive email lookup used to enforce unique emails during registration, user management, and import. */
    java.util.List<User> findByEmailIgnoreCase(String email);

    /** Returns true when at least one user already holds {@code roleName} (used for one-time admin bootstrap, A03). */
    @org.springframework.data.jpa.repository.Query("SELECT COUNT(u) > 0 FROM User u JOIN u.roles r WHERE r.name = :roleName")
    boolean existsByRoleName(@org.springframework.data.repository.query.Param("roleName") String roleName);

    /**
     * One page of the user list. The text is searched in the name, username, email, groups and departments.
     *
     * @param enabled only accounts in this state, or null for all
     */
    default Page<User> search(String q, Boolean enabled, Pageable pageable) {
        return findAll((user, query, cb) -> {
            if (query.getResultType() != Long.class) {
                query.orderBy(cb.asc(user.get("username")));
            }
            // Groups and departments are matched through subqueries, so a user never appears twice.
            var names = new java.util.ArrayList<jakarta.persistence.criteria.Expression<String>>(java.util.List.of(
                    user.get("username"), user.get("fullName"), user.get("email")));
            var roles = query.subquery(String.class);
            var role = roles.correlate(user).join("roles");
            roles.select(cb.function("string_agg", String.class,
                    cb.concat(cb.coalesce(role.get("displayName"), ""), role.<String>get("name")), cb.literal(" ")));
            var departments = query.subquery(String.class);
            var department = departments.correlate(user).join("departments");
            departments.select(cb.function("string_agg", String.class,
                    department.<String>get("name"), cb.literal(" ")));
            names.add(roles);
            names.add(departments);
            var text = TextSearch.matches(cb, q, names);
            return enabled == null ? text : cb.and(text, cb.equal(user.get("enabled"), enabled));
        }, pageable);
    }

    /** Lets one transaction at a time change what is counted for an account. */
    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @org.springframework.data.jpa.repository.Query("SELECT u FROM User u WHERE u.id = :id")
    java.util.Optional<User> lockById(@org.springframework.data.repository.query.Param("id") Long id);
}
