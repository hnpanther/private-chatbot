package com.hnp.privatechatbot.storage;

import com.hnp.privatechatbot.service.DocumentStorageService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Object;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The same two namespaces against SeaweedFS, the image already on this machine
 * ({@code chrislusf/seaweedfs:4.48}). Skipped when Docker is not running.
 */
class S3SeaweedStoreTest {

    private static final String CONTAINER = "pcb-seaweed-s3-test";
    private static final String BUCKET = "chatbot-test";
    private static final String ACCESS_KEY = "suite-access-key";
    private static final String SECRET_KEY = "suite-secret-key-not-a-real-one";

    private static String endpoint;
    private static S3Client client;

    @TempDir
    Path temp;

    @BeforeAll
    static void startSeaweed() throws Exception {
        Assumptions.assumeTrue(commandSucceeds("docker", "info"), "Docker is not available");
        Path config = Path.of("target", "seaweed-s3.json");
        Files.createDirectories(config.getParent());
        Files.writeString(config, """
                {"identities":[{"name":"suite","credentials":[{"accessKey":"%s","secretKey":"%s"}],
                "actions":["Admin","Read","Write","List","Tagging"]}]}
                """.formatted(ACCESS_KEY, SECRET_KEY));
        commandSucceeds("docker", "rm", "-f", CONTAINER);
        String volume = config.toAbsolutePath() + ":/etc/seaweedfs/s3.json:ro";
        Assumptions.assumeTrue(commandSucceeds("docker", "run", "-d", "--name", CONTAINER,
                "-p", "127.0.0.1::8333", "-v", volume, "chrislusf/seaweedfs:4.48",
                "server", "-dir=/data", "-ip.bind=0.0.0.0",
                "-s3", "-s3.port=8333", "-s3.config=/etc/seaweedfs/s3.json"),
                "SeaweedFS did not start");
        String mapping = commandOutput("docker", "port", CONTAINER, "8333").lines()
                .map(String::trim).filter(line -> line.contains(":")).findFirst().orElse("");
        Assumptions.assumeFalse(mapping.isBlank(), "SeaweedFS published no S3 port");
        String port = mapping.substring(mapping.lastIndexOf(':') + 1).trim();
        endpoint = "http://127.0.0.1:" + port;
        waitUntilS3Answers();
        StorageProperties.S3 settings = settings();
        client = BlobStoreConfig.newS3Client(settings);
        createBucket();
    }

    @AfterAll
    static void stopSeaweed() throws Exception {
        if (client != null) {
            client.close();
        }
        if (endpoint != null) {
            commandSucceeds("docker", "rm", "-f", CONTAINER);
        }
    }

    @Test
    void documentsAndChatFilesShareOneBucketAndStayInSeparatePrefixes() throws Exception {
        StorageProperties.S3 settings = settings();
        try (S3Client shared = BlobStoreConfig.newS3Client(settings)) {
            DocumentStorageService storage = new DocumentStorageService(
                    new S3BlobStore(shared, BUCKET, "chatbot/documents/", false),
                    new S3BlobStore(shared, BUCKET, "chatbot/chat-attachments/", false),
                    temp.toString());
            byte[] documentBytes = "دانش سازمانی".getBytes(StandardCharsets.UTF_8);
            byte[] chatBytes = "فایل خصوصی".getBytes(StandardCharsets.UTF_8);
            DocumentStorageService.StoredFile document = storage.store(
                    "راهنما.txt", new ByteArrayInputStream(documentBytes));
            DocumentStorageService.StoredFile chat = storage.storeChatAttachment(
                    "یادداشت.txt", new ByteArrayInputStream(chatBytes));

            assertThat(document.storedRelativePath()).startsWith("documents/");
            assertThat(chat.storedRelativePath()).startsWith("chat-attachments/");
            assertThat(storage.exists(document.storedRelativePath())).isTrue();
            assertThat(storage.exists(chat.storedRelativePath())).isTrue();
            try (var in = storage.openStream(document.storedRelativePath())) {
                assertThat(in.readAllBytes()).isEqualTo(documentBytes);
            }
            try (var in = storage.openStream(chat.storedRelativePath())) {
                assertThat(in.readAllBytes()).isEqualTo(chatBytes);
            }

            List<String> keys = new ArrayList<>();
            shared.listObjectsV2Paginator(request -> request.bucket(BUCKET).prefix("chatbot/"))
                    .contents().stream().map(S3Object::key).forEach(keys::add);
            assertThat(keys).anyMatch(key -> key.startsWith("chatbot/documents/"));
            assertThat(keys).anyMatch(key -> key.startsWith("chatbot/chat-attachments/"));
            assertThat(keys).noneMatch(key -> key.contains("documents/chat-attachments")
                    || key.contains("chat-attachments/documents"));

            storage.deleteQuietly(chat.storedRelativePath());
            assertThat(storage.exists(chat.storedRelativePath())).isFalse();
            assertThat(storage.exists(document.storedRelativePath())).isTrue();
        }
    }

    private static StorageProperties.S3 settings() {
        StorageProperties.S3 settings = new StorageProperties.S3();
        settings.setEndpoint(endpoint);
        settings.setRegion("us-east-1");
        settings.setBucket(BUCKET);
        settings.setAccessKey(ACCESS_KEY);
        settings.setSecretKey(SECRET_KEY);
        settings.setPathStyle(true);
        return settings;
    }

    private static void waitUntilS3Answers() throws Exception {
        long deadline = System.nanoTime() + java.time.Duration.ofMinutes(2).toNanos();
        while (System.nanoTime() < deadline) {
            String logs = commandOutput("docker", "logs", CONTAINER);
            if (logs.contains("Start Seaweed S3 API Server")) {
                return;
            }
            Thread.sleep(500);
        }
        Assumptions.abort("SeaweedFS S3 gateway did not start");
    }

    private static void createBucket() throws InterruptedException {
        RuntimeException last = null;
        for (int attempt = 0; attempt < 40; attempt++) {
            try {
                client.createBucket(request -> request.bucket(BUCKET));
                return;
            } catch (RuntimeException e) {
                last = e;
                Thread.sleep(500);
            }
        }
        throw new IllegalStateException("The test bucket could not be created", last);
    }

    private static boolean commandSucceeds(String... command) throws Exception {
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        process.getInputStream().readAllBytes();
        return process.waitFor() == 0;
    }

    private static String commandOutput(String... command) throws Exception {
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes());
        process.waitFor();
        return output;
    }
}
