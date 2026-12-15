package com.hnp.privatechatbot.storage;

import com.hnp.privatechatbot.service.DocumentStorageService;
import com.hnp.privatechatbot.service.TikaWorkQueue;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The filesystem/S3 switch, the two namespaces, and the single Tika worker. */
class StorageBackendTest {

    @TempDir
    Path temp;

    @Test
    void filesystemNamespacesStayApartAndKeepTheRowKey() throws Exception {
        DocumentStorageService storage = new DocumentStorageService(temp.toString());
        DocumentStorageService.StoredFile document = storage.store(
                "راهنما.txt", new ByteArrayInputStream("سلام".getBytes(StandardCharsets.UTF_8)));
        DocumentStorageService.StoredFile chat = storage.storeChatAttachment(
                "یادداشت.txt", new ByteArrayInputStream("خصوصی".getBytes(StandardCharsets.UTF_8)));

        assertThat(document.storedRelativePath()).startsWith("documents/");
        assertThat(chat.storedRelativePath()).startsWith("chat-attachments/");
        assertThat(storage.exists(document.storedRelativePath())).isTrue();
        assertThat(storage.exists(chat.storedRelativePath())).isTrue();
        assertThat(temp.resolve(document.storedRelativePath())).exists();
        assertThat(temp.resolve(chat.storedRelativePath())).exists();

        storage.deleteQuietly(chat.storedRelativePath());
        assertThat(storage.exists(chat.storedRelativePath())).isFalse();
        assertThat(storage.exists(document.storedRelativePath())).isTrue();
    }

    @Test
    void overlappingDirectoriesAndABadTypeStopTheStart() {
        StorageProperties properties = new StorageProperties();
        properties.setType("filesystem");
        StorageBackend backend = StorageBackend.from(properties);
        backend.namespace("documents/", temp.resolve("data"));

        assertThatThrownBy(() -> backend.namespace("chat-attachments/", temp.resolve("data").resolve("nested")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("overlap");

        properties.setType("nope");
        assertThatThrownBy(() -> StorageBackend.from(properties))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("filesystem or s3");
    }

    @Test
    void s3WithoutABucketDoesNotOpenAConnection() {
        StorageProperties properties = new StorageProperties();
        properties.setType("s3");

        assertThatThrownBy(() -> StorageBackend.from(properties))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("app.storage.s3.bucket")
                .hasMessageContaining("app.storage.s3.access-key")
                .hasMessageContaining("app.storage.s3.secret-key");
    }

    @Test
    void oneWorkerRunsExtractionsOneAtATime() throws Exception {
        TikaWorkQueue queue = new TikaWorkQueue();
        AtomicInteger concurrent = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        CountDownLatch done = new CountDownLatch(2);
        ExecutorService callers = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < 2; i++) {
                callers.submit(() -> {
                    queue.exclusive(() -> {
                        int now = concurrent.incrementAndGet();
                        peak.accumulateAndGet(now, Math::max);
                        Thread.sleep(40);
                        concurrent.decrementAndGet();
                        return null;
                    });
                    done.countDown();
                    return null;
                });
            }
            assertThat(done.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThat(peak.get()).isEqualTo(1);
        } finally {
            callers.shutdownNow();
            queue.shutdown();
        }
    }
}
