package com.hnp.privatechatbot.storage;

import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;

import java.io.File;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * One namespace's bytes under a directory. A write lands in a temporary file and then moves into
 * place, and every key is resolved inside the root before it is touched. Knowledge documents and
 * private chat files each keep the directory they already used under {@code app.storage.data-dir}.
 */
@Slf4j
public class FilesystemBlobStore implements BlobStore {

    private final Path root;

    public FilesystemBlobStore(Path root) {
        this.root = root.toAbsolutePath().normalize();
    }

    /** The absolute directory of this namespace. */
    public Path root() {
        return root;
    }

    @Override
    public void put(String key, byte[] content, String contentType) throws IOException {
        Path target = resolveWithinRoot(key);
        Files.createDirectories(target.getParent());
        Path temp = Files.createTempFile(target.getParent(), "upload-", ".part");
        try {
            Files.write(temp, content);
            moveIntoPlace(temp, target);
        } catch (IOException e) {
            Files.deleteIfExists(temp);
            throw e;
        }
    }

    @Override
    public void putFile(String key, Path source, String contentType) throws IOException {
        Path target = resolveWithinRoot(key);
        Files.createDirectories(target.getParent());
        Path temp = Files.createTempFile(target.getParent(), "upload-", ".part");
        try {
            Files.copy(source, temp, StandardCopyOption.REPLACE_EXISTING);
            moveIntoPlace(temp, target);
        } catch (IOException e) {
            Files.deleteIfExists(temp);
            throw e;
        }
    }

    private static void moveIntoPlace(Path temp, Path target) throws IOException {
        try {
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    @Override
    public Resource open(String key) {
        return new FileSystemResource(resolveWithinRoot(key));
    }

    @Override
    public boolean exists(String key) {
        return Files.isRegularFile(resolveWithinRoot(key));
    }

    @Override
    public void delete(String key) throws IOException {
        Files.deleteIfExists(resolveWithinRoot(key));
    }

    @Override
    public void forEachUnder(String folder, Predicate<StoredBlob> consumer) throws IOException {
        Path start = folder == null || folder.isBlank() ? root : resolveWithinRoot(folder);
        if (!Files.isDirectory(start)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(start)) {
            Iterator<Path> it = walk.filter(Files::isRegularFile).iterator();
            while (it.hasNext()) {
                Path path = it.next();
                StoredBlob blob;
                try {
                    String key = root.relativize(path).toString().replace(File.separatorChar, '/');
                    blob = new StoredBlob(key, Files.size(path), Files.getLastModifiedTime(path).toMillis());
                } catch (IOException e) {
                    log.warn("Skipping unreadable stored file {}: {}", path, e.getMessage());
                    continue;
                }
                if (!consumer.test(blob)) {
                    return;
                }
            }
        }
    }

    @Override
    public int pruneEmptyDirectories() throws IOException {
        if (!Files.isDirectory(root)) {
            return 0;
        }
        List<Path> directories;
        try (Stream<Path> walk = Files.walk(root)) {
            directories = walk.filter(Files::isDirectory)
                    .filter(p -> !p.equals(root))
                    .sorted(Comparator.comparingInt(Path::getNameCount).reversed())
                    .toList();
        }
        int removed = 0;
        for (Path dir : directories) {
            try (Stream<Path> entries = Files.list(dir)) {
                if (entries.findAny().isPresent()) {
                    continue;
                }
            } catch (IOException e) {
                continue;
            }
            try {
                Files.delete(dir);
                removed++;
            } catch (IOException e) {
                log.debug("Could not remove empty storage directory {}: {}", dir, e.getMessage());
            }
        }
        return removed;
    }

    @Override
    public boolean reachable() {
        return true;
    }

    @Override
    public String describe() {
        return "the filesystem, under " + root;
    }

    /**
     * Resolves a key under the root and refuses one that escapes it. Keys are generated by the
     * application, so an escaping key is refused rather than followed.
     */
    private Path resolveWithinRoot(String key) {
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("Storage key is required.");
        }
        Path resolved = root.resolve(key).normalize();
        if (!resolved.startsWith(root) || resolved.equals(root)) {
            throw new IllegalArgumentException("Storage key escapes the storage root.");
        }
        return resolved;
    }
}
