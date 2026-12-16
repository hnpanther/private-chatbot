package com.hnp.privatechatbot.service;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Iterator;

/**
 * Reads image dimensions before any pixel decode and builds a metadata-free PNG working copy.
 * The original upload stays untouched for the owner download.
 */
public final class ChatImageGuard {

    /** Shown when width, height or pixel count exceeds the configured cap. */
    public static final String TOO_LARGE = "ابعاد تصویر از حد مجاز بیشتر است";

    /** Shown when the bytes are not a readable PNG or JPEG. */
    public static final String UNREADABLE = "تصویر قابل بررسی نیست";

    /** Edge and pixel caps applied before {@link ImageReader#read(int)}. */
    public record Limits(int maxEdge, long maxPixels) {
    }

    private ChatImageGuard() {
    }

    /**
     * Rejects an image whose header exceeds {@code limits}. This does not decode the raster.
     */
    public static void measure(InputStream raw, Limits limits) throws IOException {
        if (limits == null || limits.maxEdge() < 1 || limits.maxPixels() < 1) {
            throw new IllegalArgumentException(TOO_LARGE);
        }
        InputStream buffered = raw.markSupported() ? raw : new BufferedInputStream(raw);
        try (ImageInputStream stream = ImageIO.createImageInputStream(buffered)) {
            if (stream == null) {
                throw new IllegalArgumentException(UNREADABLE);
            }
            Iterator<ImageReader> readers = ImageIO.getImageReaders(stream);
            if (!readers.hasNext()) {
                throw new IllegalArgumentException(UNREADABLE);
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(stream, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                long pixels = (long) width * (long) height;
                if (width < 1 || height < 1
                        || width > limits.maxEdge()
                        || height > limits.maxEdge()
                        || pixels > limits.maxPixels()) {
                    throw new IllegalArgumentException(TOO_LARGE);
                }
            } catch (IllegalArgumentException ex) {
                throw ex;
            } catch (RuntimeException | IOException ex) {
                throw new IllegalArgumentException(UNREADABLE);
            } finally {
                reader.dispose();
            }
        }
    }

    /**
     * Decodes only after {@link #measure(InputStream, Limits)} has accepted the header.
     * The result is a fresh PNG, so camera metadata from the source is not copied.
     */
    public static byte[] workingPng(byte[] source, int maxEdge) throws IOException {
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(source));
        if (image == null) {
            throw new IllegalArgumentException(UNREADABLE);
        }
        BufferedImage raster = new BufferedImage(image.getWidth(), image.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D copy = raster.createGraphics();
        try {
            copy.drawImage(image, 0, 0, null);
        } finally {
            copy.dispose();
        }
        int longest = Math.max(raster.getWidth(), raster.getHeight());
        if (maxEdge > 0 && longest > maxEdge) {
            double ratio = maxEdge / (double) longest;
            int width = Math.max(1, (int) Math.round(raster.getWidth() * ratio));
            int height = Math.max(1, (int) Math.round(raster.getHeight() * ratio));
            BufferedImage scaled = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
            Graphics2D graphics = scaled.createGraphics();
            try {
                graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                graphics.drawImage(raster, 0, 0, width, height, null);
            } finally {
                graphics.dispose();
            }
            raster = scaled;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (!ImageIO.write(raster, "png", out)) {
            throw new IllegalArgumentException(UNREADABLE);
        }
        return out.toByteArray();
    }
}
