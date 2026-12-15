package com.hnp.privatechatbot.storage;

import software.amazon.awssdk.services.s3.S3Client;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The one backend every namespace's {@link BlobStore} is built from: the filesystem, or one
 * S3-compatible bucket reached through one client.
 *
 * <p>An unknown type, or {@code s3} without a bucket and keys, or a bucket the store refuses,
 * stops the start. In {@code s3} mode the namespaces share the client; this backend closes it
 * once. On the filesystem, a directory that sits inside another namespace's directory also stops
 * the start, so one kind of file can never be deleted as if it belonged to the other.
 */
public final class StorageBackend implements AutoCloseable {

    private final String type;
    private final S3Client s3;
    private final String bucket;
    private final String prefix;
    private final List<Namespace> namespaces = new ArrayList<>();

    private record Namespace(String folder, Path root) {
    }

    private StorageBackend(String type, S3Client s3, String bucket, String prefix) {
        this.type = type;
        this.s3 = s3;
        this.bucket = bucket;
        this.prefix = prefix;
    }

    /** The backend {@code app.storage.*} describes, checked now. */
    public static StorageBackend from(StorageProperties properties) {
        String type = properties.getType() == null ? "" : properties.getType().trim().toLowerCase(Locale.ROOT);
        return switch (type) {
            case "filesystem" -> new StorageBackend(type, null, null, null);
            case "s3" -> s3(properties.getS3());
            default -> throw new IllegalStateException(
                    "app.storage.type must be filesystem or s3; it is '" + properties.getType() + "'");
        };
    }

    private static StorageBackend s3(StorageProperties.S3 settings) {
        if (!settings.missing().isEmpty()) {
            throw new IllegalStateException("app.storage.type is s3, and these are not set: "
                    + String.join(", ", settings.missing()));
        }
        S3Client client = BlobStoreConfig.newS3Client(settings);
        String prefix = S3BlobStore.normalisePrefix(settings.getPrefix());
        try {
            new S3BlobStore(client, settings.getBucket(), prefix, false).requireBucket();
        } catch (RuntimeException e) {
            client.close();
            throw e;
        }
        return new StorageBackend("s3", client, settings.getBucket().trim(), prefix);
    }

    public boolean isS3() {
        return "s3".equals(type);
    }

    /**
     * The store of one namespace.
     *
     * @param folder         its folder in the bucket, ending in {@code /}, such as {@code documents/}
     * @param filesystemRoot the directory it uses when the backend is the filesystem
     */
    public synchronized BlobStore namespace(String folder, Path filesystemRoot) {
        if (folder == null || !folder.endsWith("/") || folder.startsWith("/") || folder.contains("..")) {
            throw new IllegalArgumentException("A namespace folder is relative and ends in '/': " + folder);
        }
        Path root = filesystemRoot.toAbsolutePath().normalize();
        for (Namespace existing : namespaces) {
            if (existing.folder().equals(folder)) {
                throw new IllegalStateException("The storage namespace " + folder + " is configured twice.");
            }
            if (!isS3() && (root.startsWith(existing.root()) || existing.root().startsWith(root))) {
                throw new IllegalStateException("The " + folder + " directory " + root + " and the "
                        + existing.folder() + " directory " + existing.root()
                        + " overlap. Knowledge documents and private chat files need a directory each.");
            }
        }
        namespaces.add(new Namespace(folder, root));
        if (isS3()) {
            return new S3BlobStore(s3, bucket, prefix + folder, false);
        }
        return new FilesystemBlobStore(root);
    }

    @Override
    public void close() {
        if (s3 != null) {
            s3.close();
        }
    }
}
