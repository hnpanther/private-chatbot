package com.hnp.privatechatbot.repository;

import com.hnp.privatechatbot.entity.User;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

/** Data access for {@link User} entities. */
public interface UserRepository extends JpaRepository<User, Long> {

    Optional<User> findByUsername(String username);

    /** Case-insensitive lookup used when resolving Active Directory principals against local accounts. */
    Optional<User> findByUsernameIgnoreCase(String username);

    /** Used at registration time to prevent duplicate usernames. */
    boolean existsByUsername(String username);

    /** Case-insensitive duplicate check so 'Ali' and 'ali' cannot coexist as separate accounts. */
    boolean existsByUsernameIgnoreCase(String username);
}
