package com.hnp.privatechatbot.storage;

import org.springframework.core.io.AbstractResource;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;

import java.io.IOException;
import java.io.InputStream;

/**
 * One object to stream, without reading it into memory. Length and time come from the
 * {@code HeadObject} that found it. Each {@link #getInputStream()} opens the object on its first
 * read, and a skip before that read becomes the start of a ranged {@code GetObject}. Closing
 * before the end aborts the connection instead of draining the rest.
 */
final class S3ObjectResource extends AbstractResource {

    private final S3Client s3;
    private final String bucket;
    private final String objectKey;
    private final long length;
    private final long lastModified;

    S3ObjectResource(S3Client s3, String bucket, String objectKey, long length, long lastModified) {
        this.s3 = s3;
        this.bucket = bucket;
        this.objectKey = objectKey;
        this.length = length;
        this.lastModified = lastModified;
    }

    @Override
    public boolean exists() {
        return true;
    }

    @Override
    public long contentLength() {
        return length;
    }

    @Override
    public long lastModified() {
        return lastModified;
    }

    @Override
    public String getFilename() {
        int slash = objectKey.lastIndexOf('/');
        return slash < 0 ? objectKey : objectKey.substring(slash + 1);
    }

    @Override
    public String getDescription() {
        return "S3 object " + bucket + "/" + objectKey;
    }

    @Override
    public InputStream getInputStream() {
        return new RangedObjectStream();
    }

    /** Opens the object lazily, at the position skipped to, and aborts what is left on close. */
    private final class RangedObjectStream extends InputStream {

        private long position;
        private ResponseInputStream<GetObjectResponse> body;
        private boolean closed;

        @Override
        public long skip(long n) throws IOException {
            if (n <= 0) {
                return 0;
            }
            if (body == null) {
                long skipped = Math.min(n, length - position);
                position += skipped;
                return skipped;
            }
            long skipped = body.skip(n);
            position += skipped;
            return skipped;
        }

        @Override
        public int read() throws IOException {
            if (!open()) {
                return -1;
            }
            int b = body.read();
            if (b >= 0) {
                position++;
            }
            return b;
        }

        @Override
        public int read(byte[] buffer, int offset, int count) throws IOException {
            if (count == 0) {
                return 0;
            }
            if (!open()) {
                return -1;
            }
            int read = body.read(buffer, offset, count);
            if (read > 0) {
                position += read;
            }
            return read;
        }

        private boolean open() throws IOException {
            if (closed) {
                throw new IOException("Stream closed");
            }
            if (body != null) {
                return true;
            }
            if (position >= length) {
                return false;
            }
            GetObjectRequest.Builder request = GetObjectRequest.builder().bucket(bucket).key(objectKey)
                    .overrideConfiguration(S3BlobStore.QUICK);
            if (position > 0) {
                request.range("bytes=" + position + "-");
            }
            try {
                body = s3.getObject(request.build());
            } catch (SdkException e) {
                throw new IOException("S3 file storage could not read " + bucket + "/" + objectKey
                        + ": " + e.getMessage(), e);
            }
            return true;
        }

        @Override
        public void close() throws IOException {
            if (closed) {
                return;
            }
            closed = true;
            if (body == null) {
                return;
            }
            if (position < length) {
                body.abort();
            }
            body.close();
        }
    }
}
