package com.hnp.privatechatbot.storage;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.apache5.Apache5HttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3ClientBuilder;

import java.net.URI;
import java.nio.file.Path;

/**
 * One backend, two namespaces, chosen by {@code app.storage.type}:
 *
 * <pre>
 *   namespace            filesystem (default)                         s3
 *   documents/           ${app.storage.data-dir}/documents            &lt;prefix&gt;documents/
 *   chat-attachments/    ${app.storage.data-dir}/chat-attachments     &lt;prefix&gt;chat-attachments/
 * </pre>
 *
 * <p>Rows keep keys of the form {@code documents/<uuid>/<file>} and
 * {@code chat-attachments/<uuid>/<file>}. The namespace folder is that first segment, and the
 * store's key is the rest, so a tree copied from {@code ./data} lands where the rows already
 * point. Switching an installation that already has files is that copy, then the setting.
 * The start in {@code s3} mode cannot tell whether the copy was made.
 */
@Slf4j
@Configuration
@EnableConfigurationProperties(StorageProperties.class)
public class BlobStoreConfig {

    static final String DOCUMENTS_FOLDER = "documents/";
    static final String CHAT_ATTACHMENTS_FOLDER = "chat-attachments/";

    /** Closed once at shutdown, which closes the shared S3 client. */
    @Bean(destroyMethod = "close")
    public StorageBackend storageBackend(StorageProperties properties) {
        return StorageBackend.from(properties);
    }

    @Bean
    @Primary
    public BlobStore documentBlobStore(StorageBackend storageBackend,
                                       @Value("${app.storage.data-dir:./data}") String dataDir) {
        return named("Knowledge documents", storageBackend.namespace(
                DOCUMENTS_FOLDER, Path.of(dataDir, "documents")));
    }

    @Bean
    public BlobStore chatAttachmentBlobStore(StorageBackend storageBackend,
                                             @Value("${app.storage.data-dir:./data}") String dataDir) {
        return named("Private chat files", storageBackend.namespace(
                CHAT_ATTACHMENTS_FOLDER, Path.of(dataDir, "chat-attachments")));
    }

    private static BlobStore named(String what, BlobStore store) {
        log.info("{} are stored in {}", what, store.describe());
        return store;
    }

    /** Path-style by default, on the synchronous Apache 5 transport. */
    static S3Client newS3Client(StorageProperties.S3 settings) {
        S3ClientBuilder builder = S3Client.builder()
                .region(Region.of(settings.getRegion().trim()))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(settings.getAccessKey(), settings.getSecretKey())))
                .forcePathStyle(settings.isPathStyle())
                .httpClientBuilder(Apache5HttpClient.builder()
                        .maxConnections(settings.getMaxConnections())
                        .connectionTimeout(settings.getConnectTimeout())
                        .socketTimeout(settings.getReadTimeout()));
        if (settings.getEndpoint() != null && !settings.getEndpoint().isBlank()) {
            builder.endpointOverride(URI.create(settings.getEndpoint().trim()));
        }
        return builder.build();
    }
}
