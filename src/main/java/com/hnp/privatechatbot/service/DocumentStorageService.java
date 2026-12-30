package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.storage.BlobStore;
import com.hnp.privatechatbot.storage.FilesystemBlobStore;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.UUID;

/**
 * Stores knowledge documents and private chat files through one {@link BlobStore} each.
 * {@code app.storage.type=filesystem} (the default) keeps them under {@code ./data/documents} and
 * {@code ./data/chat-attachments}. {@code app.storage.type=s3} puts the same keys in
 * {@code <prefix>documents/} and {@code <prefix>chat-attachments/} of one bucket. A private chat
 * file is never written into the knowledge-document namespace.
 *
 * <p>The value saved on the row is still {@code documents/<uuid>/<file>} or
 * {@code chat-attachments/<uuid>/<file>}. The first segment selects the store; the rest is the
 * store's key. User-supplied names are a single safe segment. Bytes are hashed while they spool,
 * then moved into the store so a failed write leaves nothing half-published.
 */
@Service
@Slf4j
public class DocumentStorageService {

    /** Result returned after a file has been published into its namespace. */
    public record StoredFile(
            String originalFilename,
            String storedRelativePath,
            String extension,
            long sizeBytes,
            String sha256Hex
    ) {}

    private final BlobStore documents;
    private final BlobStore chatAttachments;
    private final Path rootDir;

    /** Filesystem stores under {@code dataDir}, for tests and for a process started without Spring. */
    public DocumentStorageService(String dataDir) {
        Path root = Path.of(dataDir).toAbsolutePath().normalize();
        this.rootDir = root;
        this.documents = new FilesystemBlobStore(root.resolve("documents"));
        this.chatAttachments = new FilesystemBlobStore(root.resolve("chat-attachments"));
    }

    @Autowired
    public DocumentStorageService(@Qualifier("documentBlobStore") BlobStore documents,
                                  @Qualifier("chatAttachmentBlobStore") BlobStore chatAttachments,
                                  @Value("${app.storage.data-dir:./data}") String dataDir) {
        this.documents = documents;
        this.chatAttachments = chatAttachments;
        this.rootDir = Path.of(dataDir).toAbsolutePath().normalize();
    }

    @PostConstruct
    public void initStorageDirectory() throws IOException {
        Files.createDirectories(rootDir.resolve("tmp"));
        if (documents instanceof FilesystemBlobStore docs) {
            Files.createDirectories(docs.root());
        }
        if (chatAttachments instanceof FilesystemBlobStore chats) {
            Files.createDirectories(chats.root());
        }
        log.info("File storage ready. Knowledge documents: {}. Private chat files: {}.",
                documents.describe(), chatAttachments.describe());
    }

    /** The filesystem root used for the upload spool and, in filesystem mode, the two namespaces. */
    public Path getRootDir() {
        return rootDir;
    }

    /**
     * Streams the upload to {@code documents/<uuid>/<safeFilename>} while computing its size and
     * SHA-256.
     */
    public StoredFile store(String originalFilename, InputStream content) throws IOException {
        return storeIn("documents", documents, originalFilename, content);
    }

    /** Streams a private chat upload to {@code chat-attachments/<uuid>/<safeFilename>}. */
    public StoredFile storeChatAttachment(String originalFilename, InputStream content) throws IOException {
        return storeIn("chat-attachments", chatAttachments, originalFilename, content);
    }

    private StoredFile storeIn(String area, BlobStore store, String originalFilename, InputStream content)
            throws IOException {
        String safeName = sanitizeFilename(originalFilename);
        String extension = extractExtension(safeName);
        String bucketUuid = UUID.randomUUID().toString();
        String innerKey = bucketUuid + "/" + safeName;

        Path spoolDir = rootDir.resolve("tmp");
        Files.createDirectories(spoolDir);
        Path spool = Files.createTempFile(spoolDir, "upload-", ".part");
        MessageDigest digest = newSha256();
        long totalBytes = 0L;
        byte[] buffer = new byte[16 * 1024];
        try (InputStream in = content; OutputStream out = Files.newOutputStream(spool)) {
            int read;
            while ((read = in.read(buffer)) != -1) {
                digest.update(buffer, 0, read);
                out.write(buffer, 0, read);
                totalBytes += read;
            }
        } catch (IOException e) {
            Files.deleteIfExists(spool);
            throw e;
        }
        if (totalBytes == 0L) {
            Files.deleteIfExists(spool);
            throw new IllegalArgumentException("Uploaded file is empty: " + safeName);
        }
        try {
            store.putFile(innerKey, spool, mediaType(extension));
        } catch (IOException e) {
            Files.deleteIfExists(spool);
            throw e;
        }
        Files.deleteIfExists(spool);

        String relativePath = area + "/" + innerKey;
        String sha256 = HexFormat.of().formatHex(digest.digest());
        log.info("Stored uploaded file: path={}, bytes={}, sha256={}",
                relativePath, totalBytes, sha256.substring(0, 12));
        return new StoredFile(safeName, relativePath, extension, totalBytes, sha256);
    }

    /** Opens a readable stream for a previously stored relative path. The caller closes it. */
    public InputStream openStream(String storedRelativePath) throws IOException {
        Located located = locate(storedRelativePath);
        return located.store().open(located.innerKey()).getInputStream();
    }

    /**
     * Whether the stored file is present. A path this service did not generate is missing.
     * A store that does not answer throws {@link UncheckedIOException}.
     */
    public boolean exists(String storedRelativePath) {
        if (storedRelativePath == null || storedRelativePath.isBlank()) {
            return false;
        }
        try {
            Located located = locate(storedRelativePath);
            return located.store().exists(located.innerKey());
        } catch (IllegalArgumentException e) {
            return false;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The byte size of a stored file. */
    public long size(String storedRelativePath) throws IOException {
        Located located = locate(storedRelativePath);
        return located.store().open(located.innerKey()).contentLength();
    }

    private BlobDeleteQueueService blobDeleteQueue;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setBlobDeleteQueue(BlobDeleteQueueService blobDeleteQueue) {
        this.blobDeleteQueue = blobDeleteQueue;
        if (blobDeleteQueue != null) {
            blobDeleteQueue.registerDeleter(this::deleteStrict);
        }
    }

    /** Deletes a stored file, throwing on backend errors so the durable outbox can retry (A16). */
    public void deleteStrict(String storedRelativePath) {
        if (storedRelativePath == null || storedRelativePath.isBlank()) {
            return;
        }
        try {
            Located located = locate(storedRelativePath);
            located.store().delete(located.innerKey());
            if (located.store() instanceof FilesystemBlobStore files) {
                Path parent = files.root().resolve(located.innerKey()).getParent();
                deleteDirectoryIfEmpty(parent);
            }
            log.debug("Deleted stored file: {}", storedRelativePath);
        } catch (IllegalArgumentException e) {
            log.warn("Skipping invalid storage path during delete '{}': {}", storedRelativePath, e.getMessage());
        } catch (Exception e) {
            throw new IllegalStateException("Blob delete failed for " + storedRelativePath + ": " + e.getMessage(), e);
        }
    }

    /** Deletes a stored file. A missing file is ignored; a store that does not answer is logged. */
    public void deleteQuietly(String storedRelativePath) {
        if (storedRelativePath == null || storedRelativePath.isBlank()) {
            return;
        }
        try {
            deleteStrict(storedRelativePath);
        } catch (Exception e) {
            log.warn("Failed to delete stored file '{}': {}", storedRelativePath, e.getMessage());
        }
    }

    /**
     * Deletes a stored file after transaction commit via the durable {@link BlobDeleteQueueService} outbox
     * so crashes or transient storage failures retry idempotently (A16).
     */
    public void deleteAfterCommit(String storedRelativePath) {
        if (storedRelativePath == null || storedRelativePath.isBlank()) {
            return;
        }
        if (blobDeleteQueue != null) {
            blobDeleteQueue.enqueueInCurrentTransaction(storedRelativePath, this::deleteStrict);
        } else {
            com.hnp.privatechatbot.util.AfterCommit.run(() -> deleteQuietly(storedRelativePath));
        }
    }

    /**
     * Resolves a relative path against the data directory and refuses one that escapes it.
     * Used to reject a client path. Object bytes are read through {@link #openStream}.
     */
    public Path resolveInsideRoot(Path relative) {
        if (relative == null) {
            throw new IllegalArgumentException("Storage path cannot be null");
        }
        Path resolved = rootDir.resolve(relative).normalize();
        if (!resolved.startsWith(rootDir) || resolved.equals(rootDir)) {
            throw new IllegalArgumentException("Refusing path outside storage directory: " + relative);
        }
        return resolved;
    }

    /** Sanitizes an arbitrary client filename into a safe single-segment Persian or Latin name. */
    public static String sanitizeFilename(String rawName) {
        if (rawName == null || rawName.isBlank()) {
            return "document.bin";
        }
        String base = rawName.replace('\\', '/');
        int slash = base.lastIndexOf('/');
        if (slash >= 0) {
            base = base.substring(slash + 1);
        }
        String cleaned = base.replaceAll("[<>:\"/\\\\|?*\\x00-\\x1F]", "_").strip();
        while (cleaned.startsWith(".")) {
            cleaned = cleaned.substring(1).strip();
        }
        if (cleaned.isEmpty()) {
            return "document.bin";
        }
        return cleaned.length() > 180 ? cleaned.substring(cleaned.length() - 180) : cleaned;
    }

    /** The lowercase extension without a leading dot, or an empty string. */
    public static String extractExtension(String filename) {
        if (filename == null) {
            return "";
        }
        int dot = filename.lastIndexOf('.');
        if (dot <= 0 || dot == filename.length() - 1) {
            return "";
        }
        String ext = filename.substring(dot + 1).trim().toLowerCase(Locale.ROOT);
        return ext.length() <= 16 ? ext : "";
    }

    private Located locate(String storedRelativePath) {
        String key = storedRelativePath.replace('\\', '/');
        if (key.startsWith("documents/")) {
            return new Located(documents, key.substring("documents/".length()));
        }
        if (key.startsWith("chat-attachments/")) {
            return new Located(chatAttachments, key.substring("chat-attachments/".length()));
        }
        throw new IllegalArgumentException("Unknown storage area: " + storedRelativePath);
    }

    private static String mediaType(String extension) {
        return switch (extension) {
            case "txt" -> "text/plain";
            case "md", "markdown" -> "text/markdown";
            case "csv" -> "text/csv";
            case "pdf" -> "application/pdf";
            case "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
            case "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation";
            case "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
            default -> "application/octet-stream";
        };
    }

    private static void deleteDirectoryIfEmpty(Path dir) {
        try {
            if (dir != null && Files.isDirectory(dir)) {
                try (var stream = Files.list(dir)) {
                    if (stream.findAny().isEmpty()) {
                        Files.deleteIfExists(dir);
                    }
                }
            }
        } catch (IOException ignored) {
            // A new upload may have reused the directory.
        }
    }

    private static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", e);
        }
    }

    private record Located(BlobStore store, String innerKey) {
    }
}
