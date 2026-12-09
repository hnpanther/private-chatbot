package com.hnp.privatechatbot.security;

import com.hnp.privatechatbot.config.AuthProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Verifies how {@link ActiveDirectoryCustomAuthenticationProvider} and {@link LdapTrustStoreSocketFactory}
 * configure JNDI failover lists, bounded timeouts, pinned PKCS12 truststores, hostname verification rules,
 * and real TLS socket handshakes — matching {@code file-management}'s Active Directory connection contract.
 */
class ActiveDirectoryConnectionTest {

    private static final String STORE_PASS = "changeit";
    private static final char[] STORE_PASS_CHARS = STORE_PASS.toCharArray();

    @TempDir
    static Path tlsDir;

    private static Path dc1KeyStore;
    private static Path dc2KeyStore;
    private static Path dc1TrustStore;

    @BeforeAll
    static void generateSelfSignedTestCertificates() throws Exception {
        dc1KeyStore = tlsDir.resolve("dc1-key.p12");
        dc2KeyStore = tlsDir.resolve("dc2-key.p12");
        dc1TrustStore = tlsDir.resolve("truststore-dc1.p12");
        Path dc1Cert = tlsDir.resolve("dc1.cer");

        String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();

        runTool(keytool, "-genkeypair", "-alias", "dc1", "-keyalg", "RSA", "-keysize", "2048",
                "-dname", "CN=dc1.site.test", "-validity", "30",
                "-keystore", dc1KeyStore.toString(), "-storetype", "PKCS12", "-storepass", STORE_PASS);

        runTool(keytool, "-genkeypair", "-alias", "dc2", "-keyalg", "RSA", "-keysize", "2048",
                "-dname", "CN=dc2.site.test", "-validity", "30",
                "-keystore", dc2KeyStore.toString(), "-storetype", "PKCS12", "-storepass", STORE_PASS);

        runTool(keytool, "-exportcert", "-alias", "dc1", "-file", dc1Cert.toString(),
                "-keystore", dc1KeyStore.toString(), "-storetype", "PKCS12", "-storepass", STORE_PASS);

        runTool(keytool, "-importcert", "-noprompt", "-alias", "dc1", "-file", dc1Cert.toString(),
                "-keystore", dc1TrustStore.toString(), "-storetype", "PKCS12", "-storepass", STORE_PASS);
    }

    @AfterEach
    void resetTlsGlobals() {
        System.clearProperty("com.sun.jndi.ldap.object.disableEndpointIdentification");
        LdapTrustStoreSocketFactory.reset();
    }

    @Test
    @DisplayName("Servers separated by spaces or commas are normalized into a space-separated JNDI failover list")
    void serversAreNormalizedIntoFailoverList() {
        assertThat(ActiveDirectoryCustomAuthenticationProvider.providerUrlOf(
                "ldaps://dc1.site.test:636, ldaps://dc2.site.test:636"))
                .isEqualTo("ldaps://dc1.site.test:636 ldaps://dc2.site.test:636");
        assertThat(ActiveDirectoryCustomAuthenticationProvider.providerUrlOf(
                "  ldaps://dc1.site.test:636   ldaps://dc2.site.test:636  "))
                .isEqualTo("ldaps://dc1.site.test:636 ldaps://dc2.site.test:636");
        assertThat(ActiveDirectoryCustomAuthenticationProvider.providerUrlOf("ldaps://only.site.test"))
                .isEqualTo("ldaps://only.site.test");
        assertThat(ActiveDirectoryCustomAuthenticationProvider.providerUrlOf(null)).isEmpty();
        assertThat(ActiveDirectoryCustomAuthenticationProvider.providerUrlOf(" , ")).isEmpty();
    }

    @Test
    @DisplayName("Every bind carries explicit connect and read timeouts in the JNDI environment")
    void timeoutsAreAlwaysSet() {
        ActiveDirectoryCustomAuthenticationProvider provider = provider(
                Map.of("connectTimeoutMs", 3000, "readTimeoutMs", 7000, "trustStore", ""));

        Map<String, Object> env = provider.contextEnvironment();

        assertThat(env).containsEntry("com.sun.jndi.ldap.connect.timeout", "3000");
        assertThat(env).containsEntry("com.sun.jndi.ldap.read.timeout", "7000");
    }

    @Test
    @DisplayName("Configuring a truststore registers LdapTrustStoreSocketFactory in the JNDI environment")
    void truststoreRegistersSocketFactoryInEnvironment() {
        ActiveDirectoryCustomAuthenticationProvider provider = provider(Map.of(
                "trustStore", dc1TrustStore.toString(),
                "trustStorePassword", STORE_PASS,
                "trustStoreType", "PKCS12"));

        provider.prepare();

        assertThat(provider.contextEnvironment())
                .containsEntry("java.naming.ldap.factory.socket", LdapTrustStoreSocketFactory.class.getName());
    }

    @Test
    @DisplayName("Disabling hostname verification without a truststore pin fails fast at startup")
    void hostnameVerificationCannotBeDisabledWithoutTruststore() {
        ActiveDirectoryCustomAuthenticationProvider provider = provider(
                Map.of("verifyHostname", false, "trustStore", ""));

        assertThatThrownBy(provider::prepare)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("requires a truststore");
        assertThat(System.getProperty("com.sun.jndi.ldap.object.disableEndpointIdentification")).isNull();
    }

    @Test
    @DisplayName("Disabling hostname verification with a pinning truststore sets the JNDI endpoint flag")
    void hostnameVerificationOffWithTruststorePin() {
        ActiveDirectoryCustomAuthenticationProvider provider = provider(Map.of(
                "verifyHostname", false,
                "trustStore", dc1TrustStore.toString(),
                "trustStorePassword", STORE_PASS));

        provider.prepare();

        assertThat(System.getProperty("com.sun.jndi.ldap.object.disableEndpointIdentification")).isEqualTo("true");
    }

    @Test
    @DisplayName("Pinned truststore accepts the pinned controller certificate and rejects other self-signed certificates")
    void truststoreActsAsCertificatePin() throws Exception {
        LdapTrustStoreSocketFactory.configure(dc1TrustStore, STORE_PASS, "PKCS12");

        assertThat(handshakeAgainst(dc1KeyStore)).as("dc1 certificate is pinned in truststore").isNull();
        assertThat(handshakeAgainst(dc2KeyStore)).as("dc2 certificate is not trusted")
                .isInstanceOf(SSLHandshakeException.class);
    }

    @Test
    @DisplayName("verify-certificate=false trusts all server certificates and disables hostname checking")
    void disableCertificateVerificationAcceptsAnyController() throws Exception {
        ActiveDirectoryCustomAuthenticationProvider provider = provider(
                Map.of("verifyCertificate", false, "trustStore", ""));

        provider.prepare();

        assertThat(provider.contextEnvironment())
                .containsEntry("java.naming.ldap.factory.socket", LdapTrustStoreSocketFactory.class.getName());
        assertThat(System.getProperty("com.sun.jndi.ldap.object.disableEndpointIdentification")).isEqualTo("true");
        assertThat(handshakeAgainst(dc1KeyStore)).isNull();
        assertThat(handshakeAgainst(dc2KeyStore)).isNull();
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    private static Throwable handshakeAgainst(Path serverKeyStore) throws Exception {
        KeyStore keys = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(serverKeyStore)) {
            keys.load(in, STORE_PASS_CHARS);
        }
        KeyManagerFactory keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keyManagers.init(keys, STORE_PASS_CHARS);
        SSLContext serverContext = SSLContext.getInstance("TLS");
        serverContext.init(keyManagers.getKeyManagers(), null, null);

        try (SSLServerSocket server = (SSLServerSocket) serverContext.getServerSocketFactory()
                .createServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            CompletableFuture<Void> serverSide = CompletableFuture.runAsync(() -> {
                try (SSLSocket accepted = (SSLSocket) server.accept()) {
                    accepted.startHandshake();
                } catch (IOException ignored) {
                    // Client-side handshake outcome is what the test asserts
                }
            });
            try (SSLSocket client = (SSLSocket) LdapTrustStoreSocketFactory.getDefault()
                    .createSocket(InetAddress.getLoopbackAddress(), server.getLocalPort())) {
                client.startHandshake();
                return null;
            } catch (SSLHandshakeException e) {
                return e;
            } finally {
                serverSide.join();
            }
        }
    }

    private static ActiveDirectoryCustomAuthenticationProvider provider(Map<String, Object> overrides) {
        AuthProperties.ActiveDirectory settings = new AuthProperties.ActiveDirectory(
                true,
                "site.test",
                "ldaps://dc1.site.test:636",
                (Integer) overrides.getOrDefault("connectTimeoutMs", 5000),
                (Integer) overrides.getOrDefault("readTimeoutMs", 10000),
                (String) overrides.getOrDefault("trustStore", ""),
                (String) overrides.getOrDefault("trustStorePassword", ""),
                (String) overrides.getOrDefault("trustStoreType", "PKCS12"),
                (Boolean) overrides.getOrDefault("verifyHostname", true),
                (Boolean) overrides.getOrDefault("verifyCertificate", true));
        return new ActiveDirectoryCustomAuthenticationProvider(null, AuthProperties.defaults().withActiveDirectory(settings));
    }

    private static void runTool(String... command) throws Exception {
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        int exit = process.waitFor();
        if (exit != 0) {
            throw new IllegalStateException("keytool exited with code " + exit);
        }
    }
}
