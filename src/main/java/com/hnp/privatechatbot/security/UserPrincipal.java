package com.hnp.privatechatbot.security;

import lombok.Getter;
import lombok.ToString;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;

import java.util.Collection;
import java.util.List;

/**
 * Spring Security principal shared across both local database authentication
 * ({@code DaoAuthenticationProvider}) and Active Directory authentication
 * ({@link ActiveDirectoryCustomAuthenticationProvider}).
 *
 * <p>Carries {@code loginType} so each provider can enforce per-account backend restrictions:
 * <ul>
 *   <li>{@code 0} — either local password or Active Directory</li>
 *   <li>{@code 1} — local database password only</li>
 *   <li>{@code 2} — Active Directory only</li>
 * </ul>
 */
@Getter
@ToString
public class UserPrincipal implements UserDetails {

    private final Long id;
    private final String username;

    @ToString.Exclude
    private final String password;

    private final boolean enabled;
    private final int loginType;
    private final long securityVersion;
    private final List<SimpleGrantedAuthority> authorities;

    public UserPrincipal(Long id,
                         String username,
                         String password,
                         boolean enabled,
                         int loginType,
                         List<SimpleGrantedAuthority> authorities) {
        this(id, username, password, enabled, loginType, 0L, authorities);
    }

    public UserPrincipal(Long id,
                         String username,
                         String password,
                         boolean enabled,
                         int loginType,
                         long securityVersion,
                         List<SimpleGrantedAuthority> authorities) {
        this.id = id;
        this.username = username;
        this.password = password;
        this.enabled = enabled;
        this.loginType = loginType;
        this.securityVersion = securityVersion;
        this.authorities = List.copyOf(authorities);
    }

    @Override
    public Collection<? extends GrantedAuthority> getAuthorities() {
        return authorities;
    }

    @Override
    public boolean isAccountNonExpired() {
        return true;
    }

    @Override
    public boolean isAccountNonLocked() {
        return true;
    }

    @Override
    public boolean isCredentialsNonExpired() {
        return true;
    }
}
