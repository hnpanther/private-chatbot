package com.hnp.privatechatbot.service;

import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.UUID;

/**
 * Manages physical disk storage of uploaded RAG documents inside the project's local
 * {@code data/} directory (configured via {@code app.storage.data-dir}, git-ignored).
 *
 * <p>Security guarantees:
 * <ul>
 *   <li>All relative paths are resolved against the normalized root directory and verified
 *       with {@link Path#startsWith(Path)} to prevent directory-traversal escapes.</li>
 *   <li>User-supplied filenames are sanitized to remove path separators, control characters,
 *       and reserved Windows device characters while preserving readable Persian and Latin names.</li>
 *   <li>Files are streamed directly to disk in 16 KB chunks while computing SHA-256 in a single pass.</li>
 * </ul>
 */
@Service
@Slf4j
public class DocumentStorageService {

    /** Result returned after streaming an uploaded file onto local disk. */
    public record StoredFile(
            String originalFilename,
            String storedRelativePath,
            String extension,
            long sizeBytes,
            String sha256Hex
    ) {}

    private final Path rootDir;

    public DocumentStorageService(@Value("${app.storage.data-dir:./data}") String dataDir) {
        this.rootDir = Path.of(dataDir).toAbsolutePath().normalize();
    }

    @PostConstruct
    public void initStorageDirectory() throws IOException {
        Files.createDirectories(rootDir.resolve("documents"));
        log.info("Local RAG document storage initialized at: {}", rootDir);
    }

    /** Returns the normalized absolute root storage directory ({@code ./data}). */
    public Path getRootDir() {
        return rootDir;
    }

    /**
     * Streams the given upload to {@code data/documents/<uuid>/<safeFilename>} while computing
     * its byte size and SHA-256 digest.
     */
    public StoredFile store(String originalFilename, InputStream content) throws IOException {
        String safeName = sanitizeFilename(originalFilename);
        String extension = extractExtension(safeName);
        String bucketUuid = UUID.randomUUID().toString();

        Path bucketDir = resolveInsideRoot(Path.of("documents", bucketUuid));
        Files.createDirectories(bucketDir);

        Path targetFile = resolveInsideRoot(Path.of("documents", bucketUuid, safeName));
        MessageDigest digest = newSha256();
        long totalBytes = 0L;
        byte[] buffer = new byte[16 * 1024];

        try (InputStream in = content;
             OutputStream out = Files.newOutputStream(
                     targetFile, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            int read;
            while ((read = in.read(buffer)) != -1) {
                digest.update(buffer, 0, read);
                out.write(buffer, 0, read);
                totalBytes += read;
            }
        } catch (IOException e) {
            Files.deleteIfExists(targetFile);
            deleteDirectoryIfEmpty(bucketDir);
            throw e;
        }

        if (totalBytes == 0L) {
            Files.deleteIfExists(targetFile);
            deleteDirectoryIfEmpty(bucketDir);
            throw new IllegalArgumentException("Uploaded file is empty: " + safeName);
        }

        String relativePath = rootDir.relativize(targetFile).toString().replace('\\', '/');
        String sha256 = HexFormat.of().formatHex(digest.digest());
        log.info("Stored uploaded document on disk: path={}, bytes={}, sha256={}",
                relativePath, totalBytes, sha256.substring(0, 12));

        return new StoredFile(safeName, relativePath, extension, totalBytes, sha256);
    }

    /** Opens a readable {@link InputStream} for a previously stored relative path. */
    public InputStream openStream(String storedRelativePath) throws IOException {
        Path file = resolveInsideRoot(Path.of(storedRelativePath));
        return Files.newInputStream(file, StandardOpenOption.READ);
    }

    /** Checks whether the stored file exists on disk. */
    public boolean exists(String storedRelativePath) {
        if (storedRelativePath == null || storedRelativePath.isBlank()) {
            return false;
        }
        try {
            return Files.isRegularFile(resolveInsideRoot(Path.of(storedRelativePath)));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /** Returns the exact byte size of a stored file on disk. */
    public long size(String storedRelativePath) throws IOException {
        return Files.size(resolveInsideRoot(Path.of(storedRelativePath)));
    }

    /** Deletes a stored file and its UUID parent folder (if empty) without throwing on missing files. */
    public void deleteQuietly(String storedRelativePath) {
        if (storedRelativePath == null || storedRelativePath.isBlank()) {
            return;
        }
        try {
            Path file = resolveInsideRoot(Path.of(storedRelativePath));
            Path parent = file.getParent();
            Files.deleteIfExists(file);
            if (parent != null && !parent.equals(rootDir) && !parent.equals(rootDir.resolve("documents"))) {
                deleteDirectoryIfEmpty(parent);
            }
            log.debug("Deleted stored file from disk: {}", storedRelativePath);
        } catch (Exception e) {
            log.warn("Failed to delete stored file '{}': {}", storedRelativePath, e.getMessage());
        }
    }

    /**
     * Resolves a relative path against {@link #rootDir} and throws {@link IllegalArgumentException}
     * if the normalized target escapes the root storage directory.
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

    /** Sanitizes an arbitrary client filename into a safe single-segment Persian/Latin filename. */
    public static String sanitizeFilename(String rawName) {
        if (rawName == null || rawName.isBlank()) {
            return "document.bin";
        }
        // Strip any client-sent directory prefix (Unix '/' or Windows '\')
        String base = rawName.replace('\\', '/');
        int slash = base.lastIndexOf('/');
        if (slash >= 0) {
            base = base.substring(slash + 1);
        }
        // Replace illegal filesystem & control characters
        String cleaned = base.replaceAll("[<>:\"/\\\\|?*\\x00-\\x1F]", "_").strip();
        // Prevent hidden dot-only names
        while (cleaned.startsWith(".")) {
            cleaned = cleaned.substring(1).strip();
        }
        if (cleaned.isEmpty()) {
            return "document.bin";
        }
        return cleaned.length() > 180 ? cleaned.substring(cleaned.length() - 180) : cleaned;
    }

    /** Extracts the lowercase extension without leading dot, or empty string if none exists. */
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

    private static void deleteDirectoryIfEmpty(Path dir) {
        try {
            if (Files.isDirectory(dir)) {
                try (var stream = Files.list(dir)) {
                    if (stream.findAny().isEmpty()) {
                        Files.deleteIfExists(dir);
                    }
                }
            }
        } catch (IOException ignored) {
        }
    }

    private static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", e);
        }
    }
}
