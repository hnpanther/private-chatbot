package com.hnp.privatechatbot.security;

import javax.net.SocketFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.X509Certificate;

/**
 * Custom TLS {@link SSLSocketFactory} used by JNDI for {@code ldaps://} connections to Active Directory.
 *
 * <p>Allows trusting internal Enterprise CA or self-signed Domain Controller certificates via a
 * dedicated truststore file without modifying the JVM's global {@code cacerts} or startup flags.
 *
 * <p>JNDI instantiates custom socket factories exclusively by calling a static no-arg
 * {@link #getDefault()} method on the class named in {@code java.naming.ldap.factory.socket}.
 * Therefore, {@link ActiveDirectoryCustomAuthenticationProvider} initializes the backing
 * {@link SSLSocketFactory} once at startup via {@link #configure} or {@link #configureTrustAll()}.
 */
public final class LdapTrustStoreSocketFactory extends SSLSocketFactory {

    private static volatile SSLSocketFactory configured;

    private final SSLSocketFactory delegate;

    private LdapTrustStoreSocketFactory(SSLSocketFactory delegate) {
        this.delegate = delegate;
    }

    /**
     * Entry point invoked reflectively by JNDI when opening an {@code ldaps://} connection.
     * Fails loudly if invoked before a trust policy has been configured.
     */
    public static SocketFactory getDefault() {
        SSLSocketFactory factory = configured;
        if (factory == null) {
            throw new IllegalStateException("LdapTrustStoreSocketFactory used before a truststore was configured");
        }
        return new LdapTrustStoreSocketFactory(factory);
    }

    /**
     * Loads trusted certificates from a PKCS12 or JKS keystore file on disk.
     *
     * @param trustStore path to the keystore file holding DC or CA certificates
     * @param password   keystore password (empty/null allowed for passwordless PKCS12 files)
     * @param type       keystore format (defaults to {@code PKCS12} when blank)
     */
    public static void configure(Path trustStore, String password, String type) {
        try (InputStream in = Files.newInputStream(trustStore)) {
            KeyStore keyStore = KeyStore.getInstance(type == null || type.isBlank() ? "PKCS12" : type);
            keyStore.load(in, password == null ? new char[0] : password.toCharArray());
            TrustManagerFactory trustManagers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            trustManagers.init(keyStore);
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, trustManagers.getTrustManagers(), null);
            configured = context.getSocketFactory();
        } catch (IOException | GeneralSecurityException e) {
            throw new IllegalStateException(
                    "Cannot load Active Directory truststore " + trustStore + ": " + e.getMessage(), e);
        }
    }

    /**
     * Configures an unverified TLS context that accepts any server certificate
     * (equivalent to {@code ssl.CERT_NONE}, used only when {@code verify-certificate=false}).
     */
    public static void configureTrustAll() {
        try {
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, new TrustManager[]{new TrustEverything()}, null);
            configured = context.getSocketFactory();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Cannot build TLS context: " + e.getMessage(), e);
        }
    }

    static boolean isConfigured() {
        return configured != null;
    }

    /** Clears static state between unit tests. */
    static void reset() {
        configured = null;
    }

    private static final class TrustEverything implements X509TrustManager {
        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) {
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) {
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    }

    // ── SSLSocketFactory Delegation ──────────────────────────────────────────

    @Override
    public String[] getDefaultCipherSuites() {
        return delegate.getDefaultCipherSuites();
    }

    @Override
    public String[] getSupportedCipherSuites() {
        return delegate.getSupportedCipherSuites();
    }

    @Override
    public Socket createSocket(Socket socket, String host, int port, boolean autoClose) throws IOException {
        return delegate.createSocket(socket, host, port, autoClose);
    }

    @Override
    public Socket createSocket() throws IOException {
        return delegate.createSocket();
    }

    @Override
    public Socket createSocket(String host, int port) throws IOException {
        return delegate.createSocket(host, port);
    }

    @Override
    public Socket createSocket(String host, int port, InetAddress localHost, int localPort) throws IOException {
        return delegate.createSocket(host, port, localHost, localPort);
    }

    @Override
    public Socket createSocket(InetAddress host, int port) throws IOException {
        return delegate.createSocket(host, port);
    }

    @Override
    public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort) throws IOException {
        return delegate.createSocket(address, port, localAddress, localPort);
    }
}
