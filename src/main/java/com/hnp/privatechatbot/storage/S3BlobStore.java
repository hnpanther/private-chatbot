package com.hnp.privatechatbot.storage;

import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.Resource;
import software.amazon.awssdk.awscore.AwsRequestOverrideConfiguration;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.S3Object;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * One namespace's bytes in one bucket of an S3-compatible store (SeaweedFS, MinIO, Ceph, or S3)
 * through the AWS SDK. The object key is {@code <prefix><storage_key>}. Knowledge documents and
 * private chat files are separate prefixes of the same bucket, so neither listing sees the other.
 *
 * <p>Only a 404 means the object is missing. A store that does not answer, or a 5xx, is
 * {@link StorageUnavailableException}. Calls that move no body are limited to a few seconds so a
 * paused store cannot hold a download for the SDK's full retry budget. An upload is limited only
 * by {@code app.storage.s3.read-timeout} of silence, because its length is the file's.
 */
@Slf4j
public class S3BlobStore implements BlobStore, AutoCloseable {

    /** One attempt of a call that moves no body, and the wait for a download's response headers. */
    static final Duration ATTEMPT_TIMEOUT = Duration.ofSeconds(5);

    /** Such a call in all, retries included. */
    static final Duration CALL_TIMEOUT = Duration.ofSeconds(15);

    /** Applied to every request that moves no body. */
    static final Consumer<AwsRequestOverrideConfiguration.Builder> QUICK =
            override -> override.apiCallAttemptTimeout(ATTEMPT_TIMEOUT).apiCallTimeout(CALL_TIMEOUT);

    /** The readiness check: one short attempt, so a hung store cannot hang the probe. */
    private static final Duration HEALTH_TIMEOUT = Duration.ofSeconds(3);

    private final S3Client s3;
    private final String bucket;
    private final String prefix;
    /** False when several namespaces share the client and the backend closes it once. */
    private final boolean ownsClient;

    /**
     * @param prefix     every key is stored under this; a trailing slash is added when missing
     * @param ownsClient {@code false} when the shared backend closes the client
     */
    public S3BlobStore(S3Client s3, String bucket, String prefix, boolean ownsClient) {
        if (bucket == null || bucket.isBlank()) {
            throw new IllegalArgumentException("An S3 store needs a bucket.");
        }
        this.s3 = s3;
        this.bucket = bucket.trim();
        this.prefix = normalisePrefix(prefix);
        this.ownsClient = ownsClient;
    }

    static String normalisePrefix(String prefix) {
        if (prefix == null) {
            return "";
        }
        String p = prefix.trim();
        while (p.startsWith("/")) {
            p = p.substring(1);
        }
        if (p.isEmpty()) {
            return "";
        }
        return p.endsWith("/") ? p : p + "/";
    }

    /** The prefix every object key starts with. */
    public String prefix() {
        return prefix;
    }

    public String bucket() {
        return bucket;
    }

    /**
     * Refuses to start against a bucket that is not there, or with credentials the store does not
     * accept. A start that stops is better than a first upload that cannot be saved.
     */
    public void requireBucket() {
        try {
            s3.headBucket(request -> request.bucket(bucket).overrideConfiguration(QUICK));
        } catch (S3Exception e) {
            String reason = switch (e.statusCode()) {
                case 404 -> "the bucket " + bucket + " does not exist; create it before switching app.storage.type to s3";
                case 301, 400 -> "the store refused the bucket " + bucket + " (" + e.statusCode()
                        + "); check app.storage.s3.region and app.storage.s3.path-style";
                case 401, 403 -> "the store refused the access key for the bucket " + bucket
                        + "; check APP_STORAGE_S3_ACCESS_KEY and APP_STORAGE_S3_SECRET_KEY";
                default -> "the store answered " + e.statusCode() + " for the bucket " + bucket;
            };
            throw new IllegalStateException("S3 file storage: " + reason, e);
        } catch (SdkClientException e) {
            throw new IllegalStateException("S3 file storage cannot be reached: " + e.getMessage(), e);
        }
    }

    @Override
    public void put(String key, byte[] content, String contentType) throws IOException {
        String objectKey = objectKey(key);
        try {
            s3.putObject(request -> request.bucket(bucket).key(objectKey)
                            .contentType(contentType == null ? "application/octet-stream" : contentType)
                            .contentLength((long) content.length),
                    RequestBody.fromBytes(content));
        } catch (SdkException e) {
            throw failure("write", objectKey, e);
        }
    }

    @Override
    public void putFile(String key, Path source, String contentType) throws IOException {
        String objectKey = objectKey(key);
        long length = Files.size(source);
        try {
            s3.putObject(request -> request.bucket(bucket).key(objectKey)
                            .contentType(contentType == null ? "application/octet-stream" : contentType)
                            .contentLength(length),
                    RequestBody.fromFile(source));
        } catch (SdkException e) {
            throw failure("write", objectKey, e);
        }
    }

    @Override
    public Resource open(String key) throws IOException {
        String objectKey = objectKey(key);
        HeadObjectResponse head = head(objectKey);
        if (head == null) {
            throw new NoSuchFileException(objectKey);
        }
        long lastModified = head.lastModified() == null ? 0L : head.lastModified().toEpochMilli();
        return new S3ObjectResource(s3, bucket, objectKey, head.contentLength(), lastModified);
    }

    @Override
    public boolean exists(String key) throws IOException {
        return head(objectKey(key)) != null;
    }

    /** One listing per folder the keys share, never one HEAD per key. */
    @Override
    public Set<String> existing(Collection<String> keys) throws IOException {
        Map<String, List<String>> byFolder = new HashMap<>();
        for (String key : keys) {
            String objectKey;
            try {
                objectKey = objectKey(key);
            } catch (IllegalArgumentException e) {
                continue;
            }
            String folder = objectKey.substring(0, objectKey.lastIndexOf('/') + 1);
            byFolder.computeIfAbsent(folder, f -> new ArrayList<>()).add(key);
        }
        Set<String> present = new HashSet<>();
        for (Map.Entry<String, List<String>> folder : byFolder.entrySet()) {
            Set<String> listed = new HashSet<>();
            try {
                for (S3Object object : s3.listObjectsV2Paginator(request -> request.bucket(bucket)
                        .prefix(folder.getKey()).delimiter("/").overrideConfiguration(QUICK)).contents()) {
                    listed.add(object.key());
                }
            } catch (SdkException e) {
                throw failure("list", folder.getKey(), e);
            }
            for (String key : folder.getValue()) {
                if (listed.contains(prefix + key)) {
                    present.add(key);
                }
            }
        }
        return present;
    }

    @Override
    public void delete(String key) throws IOException {
        String objectKey = objectKey(key);
        try {
            s3.deleteObject(request -> request.bucket(bucket).key(objectKey).overrideConfiguration(QUICK));
        } catch (SdkException e) {
            throw failure("delete", objectKey, e);
        }
    }

    @Override
    public void forEachUnder(String folder, Predicate<StoredBlob> consumer) throws IOException {
        String listed = folder == null || folder.isBlank() ? prefix : objectKey(folderKey(folder)) + "/";
        try {
            for (S3Object object : s3.listObjectsV2Paginator(request -> request.bucket(bucket).prefix(listed)
                            .overrideConfiguration(QUICK))
                    .contents()) {
                if (object.key().endsWith("/")) {
                    continue;
                }
                long lastModified = object.lastModified() == null ? 0L : object.lastModified().toEpochMilli();
                StoredBlob blob = new StoredBlob(object.key().substring(prefix.length()),
                        object.size() == null ? 0L : object.size(), lastModified);
                if (!consumer.test(blob)) {
                    return;
                }
            }
        } catch (SdkException e) {
            throw failure("list", listed, e);
        }
    }

    private static String folderKey(String folder) {
        String f = folder.endsWith("/") ? folder.substring(0, folder.length() - 1) : folder;
        if (f.isEmpty()) {
            throw new IllegalArgumentException("Storage folder is required.");
        }
        return f;
    }

    @Override
    public boolean reachable() {
        try {
            s3.headBucket(request -> request.bucket(bucket)
                    .overrideConfiguration(o -> o.apiCallTimeout(HEALTH_TIMEOUT).apiCallAttemptTimeout(HEALTH_TIMEOUT)));
            return true;
        } catch (SdkException e) {
            log.warn("S3 storage bucket {} does not answer: {}", bucket, e.getMessage());
            return false;
        }
    }

    @Override
    public String describe() {
        return "the S3 bucket " + bucket + (prefix.isEmpty() ? "" : ", under " + prefix);
    }

    @Override
    public void close() {
        if (ownsClient) {
            s3.close();
        }
    }

    private HeadObjectResponse head(String objectKey) throws IOException {
        try {
            return s3.headObject(request -> request.bucket(bucket).key(objectKey).overrideConfiguration(QUICK));
        } catch (NoSuchKeyException e) {
            return null;
        } catch (S3Exception e) {
            if (e.statusCode() == 404) {
                return null;
            }
            throw failure("read", objectKey, e);
        } catch (SdkException e) {
            throw failure("read", objectKey, e);
        }
    }

    /**
     * The object key for a storage key. An absolute key, a {@code ..} segment, or an empty segment
     * is refused, the same way the filesystem store refuses a key that leaves its root.
     */
    String objectKey(String key) {
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("Storage key is required.");
        }
        if (key.startsWith("/") || key.indexOf('\\') >= 0) {
            throw new IllegalArgumentException("Storage key escapes the storage root.");
        }
        for (String segment : key.split("/", -1)) {
            if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) {
                throw new IllegalArgumentException("Storage key escapes the storage root.");
            }
        }
        return prefix + key;
    }

    /**
     * A store that did not answer, or answered 5xx, is {@link StorageUnavailableException}.
     * A 4xx is a refusal of this request and stays a plain {@link IOException}.
     */
    private IOException failure(String action, String objectKey, SdkException e) {
        String status = e instanceof S3Exception s3e ? " (" + s3e.statusCode() + ")" : "";
        String message = "S3 file storage could not " + action + " " + bucket + "/" + objectKey
                + status + ": " + e.getMessage();
        boolean unavailable = e instanceof SdkClientException
                || (e instanceof S3Exception s3e && s3e.statusCode() >= 500);
        return unavailable ? new StorageUnavailableException(message, e) : new IOException(message, e);
    }
}
