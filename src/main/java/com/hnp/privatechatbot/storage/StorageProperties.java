package com.hnp.privatechatbot.storage;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * {@code app.storage.*}: which backend holds knowledge documents and private chat files, and how
 * to reach an S3-compatible one. On the filesystem each namespace keeps its directory under
 * {@code app.storage.data-dir}.
 */
@ConfigurationProperties(prefix = "app.storage")
@Getter
@Setter
public class StorageProperties {

    /** {@code filesystem} (default) or {@code s3}. */
    private String type = "filesystem";

    private S3 s3 = new S3();

    /** Connection settings for {@code app.storage.type=s3}. Ignored on the filesystem. */
    @Getter
    @Setter
    public static class S3 {

        /** An internal endpoint such as {@code https://minio.plant.local:9000}. Blank only for AWS itself. */
        private String endpoint = "";

        private String region = "us-east-1";

        private String bucket = "";

        /**
         * Every object of this installation is under it. Knowledge documents are
         * {@code <prefix>documents/} and private chat files are {@code <prefix>chat-attachments/}.
         */
        private String prefix = "chatbot/";

        /** The bucket is in the path, which is what MinIO, SeaweedFS and most on-premises stores expect. */
        private boolean pathStyle = true;

        private String accessKey = "";

        private String secretKey = "";

        /** How long to wait to open a connection. */
        private Duration connectTimeout = Duration.ofSeconds(5);

        /** Silence on an open connection. A transfer of any size is limited only by this. */
        private Duration readTimeout = Duration.ofSeconds(30);

        /** Connections to the store. A download holds one until its last byte. */
        private int maxConnections = 32;

        /** Settings an S3 store cannot start without, by property name. */
        public List<String> missing() {
            List<String> missing = new ArrayList<>();
            if (bucket == null || bucket.isBlank()) {
                missing.add("app.storage.s3.bucket");
            }
            if (accessKey == null || accessKey.isBlank()) {
                missing.add("app.storage.s3.access-key");
            }
            if (secretKey == null || secretKey.isBlank()) {
                missing.add("app.storage.s3.secret-key");
            }
            if (region == null || region.isBlank()) {
                missing.add("app.storage.s3.region");
            }
            return missing;
        }
    }
}
