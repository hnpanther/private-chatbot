package com.hnp.privatechatbot.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Strongly-typed authentication configuration properties mirroring the Active Directory
 * and brute-force lockout parameters of the {@code file-management} platform.
 *
 * <p>Bound from {@code app.auth.*} in {@code application.properties}:
 * <ul>
 *   <li>{@code app.auth.lockout.max-failed-attempts} (default: 5)</li>
 *   <li>{@code app.auth.lockout.lock-minutes} (default: 15)</li>
 *   <li>{@code app.auth.ldap.activedirectory.enabled} (default: false)</li>
 *   <li>{@code app.auth.ldap.activedirectory.domain}</li>
 *   <li>{@code app.auth.ldap.activedirectory.url}</li>
 *   <li>{@code app.auth.ldap.activedirectory.connect-timeout-ms} (default: 5000)</li>
 *   <li>{@code app.auth.ldap.activedirectory.read-timeout-ms} (default: 10000)</li>
 *   <li>{@code app.auth.ldap.activedirectory.truststore}</li>
 *   <li>{@code app.auth.ldap.activedirectory.truststore-password}</li>
 *   <li>{@code app.auth.ldap.activedirectory.truststore-type} (default: PKCS12)</li>
 *   <li>{@code app.auth.ldap.activedirectory.verify-hostname} (default: true)</li>
 *   <li>{@code app.auth.ldap.activedirectory.verify-certificate} (default: true)</li>
 * </ul>
 *
 * @param ldap    Active Directory / LDAPS connection settings
 * @param lockout In-memory consecutive failed sign-in lockout policy
 */
@Validated
@ConfigurationProperties(prefix = "app.auth")
public record AuthProperties(@Valid Ldap ldap, @Valid Lockout lockout) {

    public AuthProperties {
        ldap = ldap == null ? new Ldap(null) : ldap;
        lockout = lockout == null ? new Lockout(null, null) : lockout;
    }

    /** Returns an instance populated with all documented default values. */
    public static AuthProperties defaults() {
        return new AuthProperties(null, null);
    }

    /** Returns a copy with custom Active Directory settings (primarily for unit testing). */
    public AuthProperties withActiveDirectory(ActiveDirectory activeDirectory) {
        return new AuthProperties(new Ldap(activeDirectory), lockout);
    }

    /**
     * Brute-force protection settings per username.
     *
     * @param maxFailedAttempts consecutive wrong passwords before a username is temporarily locked (default: 5)
     * @param lockMinutes       duration in minutes the username stays locked, even with the right password (default: 15)
     */
    public record Lockout(@Min(1) Integer maxFailedAttempts, @Min(1) Integer lockMinutes) {
        public Lockout {
            maxFailedAttempts = maxFailedAttempts == null ? 5 : maxFailedAttempts;
            lockMinutes = lockMinutes == null ? 15 : lockMinutes;
        }
    }

    /** Wrapper matching the {@code auth.ldap.activedirectory.*} property hierarchy. */
    public record Ldap(@Valid ActiveDirectory activedirectory) {
        public Ldap {
            activedirectory = activedirectory == null
                    ? new ActiveDirectory(null, null, null, null, null, null, null, null, null, null)
                    : activedirectory;
        }
    }

    /**
     * Active Directory / LDAPS connection and TLS verification settings.
     *
     * @param enabled            whether Active Directory takes part in authentication
     * @param domain             UPN domain suffix users authenticate against (e.g. {@code corp.example.com})
     * @param url                one or more controller URLs separated by spaces or commas (tried in order)
     * @param connectTimeoutMs   per-controller TCP/TLS connection timeout in milliseconds (default: 5000)
     * @param readTimeoutMs      LDAP bind/search response timeout in milliseconds (default: 10000)
     * @param truststore         path to a PKCS12/JKS file pinning DC certificates or internal CA (blank = JVM cacerts)
     * @param truststorePassword password for the truststore file (masked in {@link #toString()})
     * @param truststoreType     keystore format, defaults to {@code PKCS12}
     * @param verifyHostname     whether the server certificate SAN/CN must match the URL host (requires truststore when false)
     * @param verifyCertificate  {@code false} disables all certificate and hostname verification (logged as a loud warning)
     */
    public record ActiveDirectory(Boolean enabled,
                                  String domain,
                                  String url,
                                  @Min(1) Integer connectTimeoutMs,
                                  @Min(1) Integer readTimeoutMs,
                                  String truststore,
                                  String truststorePassword,
                                  String truststoreType,
                                  Boolean verifyHostname,
                                  Boolean verifyCertificate) {
        public ActiveDirectory {
            enabled = enabled != null && enabled;
            domain = domain == null ? "" : domain;
            url = url == null ? "" : url;
            connectTimeoutMs = connectTimeoutMs == null ? 5000 : connectTimeoutMs;
            readTimeoutMs = readTimeoutMs == null ? 10000 : readTimeoutMs;
            truststore = truststore == null ? "" : truststore;
            truststorePassword = truststorePassword == null ? "" : truststorePassword;
            truststoreType = truststoreType == null || truststoreType.isBlank() ? "PKCS12" : truststoreType;
            verifyHostname = verifyHostname == null || verifyHostname;
            verifyCertificate = verifyCertificate == null || verifyCertificate;
        }

        /** Masks the truststore password so configuration logs never leak credentials. */
        @Override
        public String toString() {
            return "ActiveDirectory[enabled=" + enabled + ", domain=" + domain + ", url=" + url
                    + ", connectTimeoutMs=" + connectTimeoutMs + ", readTimeoutMs=" + readTimeoutMs
                    + ", truststore=" + truststore
                    + ", truststorePassword=" + (truststorePassword.isEmpty() ? "" : "***")
                    + ", truststoreType=" + truststoreType
                    + ", verifyHostname=" + verifyHostname
                    + ", verifyCertificate=" + verifyCertificate + "]";
        }
    }
}
