package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.entity.AttachmentFormat;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Checks that a private upload is one of the supported types and does not carry active content.
 * The filename extension and the file bytes must agree. Remote links and macros are rejected.
 */
public final class ChatFileInspector {

    private static final int ZIP_ENTRY_LIMIT = 400;
    private static final int TEXT_PROBE = 8192;
    private static final int PDF_PROBE = 512 * 1024;
    private static final int PDF_TAIL = 64 * 1024;
    /** Real unpacked sizes. The sizes written in the archive are not reliable. */
    private static final long ZIP_ENTRY_BYTES = 100_000_000L;
    private static final long ZIP_TOTAL_BYTES = 300_000_000L;

    private ChatFileInspector() {
    }

    /** Returns the matching format, or throws a Persian message the chat page can show. */
    public static AttachmentFormat inspect(String filename, InputStream raw) throws IOException {
        AttachmentFormat declared = AttachmentFormat.fromExtension(extension(filename));
        if (declared == null) {
            throw new IllegalArgumentException("این پسوند مجاز نیست. فرمت‌های قابل قبول: txt، md، csv، pdf، docx، pptx، xlsx، png، jpg");
        }
        BufferedInputStream in = new BufferedInputStream(raw);
        in.mark(PDF_PROBE + 8);
        byte[] head = in.readNBytes(8);
        in.reset();
        return switch (declared) {
            case PDF -> inspectPdf(in, head);
            case DOCX, PPTX, XLSX -> inspectOffice(in, head, declared);
            case TXT, MARKDOWN, CSV -> inspectText(in, head, declared);
            case PNG -> inspectPng(head);
            case JPEG -> inspectJpeg(head);
        };
    }

    private static AttachmentFormat inspectPng(byte[] head) {
        byte[] signature = new byte[]{(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A};
        if (!startsWith(head, signature)) {
            throw new IllegalArgumentException("محتوای فایل با تصویر PNG هم‌خوان نیست");
        }
        return AttachmentFormat.PNG;
    }

    private static AttachmentFormat inspectJpeg(byte[] head) {
        if (head.length < 3 || (head[0] & 0xFF) != 0xFF || (head[1] & 0xFF) != 0xD8 || (head[2] & 0xFF) != 0xFF) {
            throw new IllegalArgumentException("محتوای فایل با تصویر JPEG هم‌خوان نیست");
        }
        return AttachmentFormat.JPEG;
    }

    private static AttachmentFormat inspectPdf(InputStream in, byte[] head) throws IOException {
        if (head.length < 5 || head[0] != '%' || head[1] != 'P' || head[2] != 'D' || head[3] != 'F') {
            throw new IllegalArgumentException("محتوای فایل با PDF هم‌خوان نیست");
        }
        byte[] probe = in.readNBytes(PDF_PROBE);
        String latin = new String(probe, StandardCharsets.ISO_8859_1);
        // The trailer with this entry is usually at the end of the file.
        byte[] window = new byte[64 * 1024];
        byte[] tail = new byte[0];
        for (int read; (read = in.readNBytes(window, 0, window.length)) > 0; ) {
            byte[] joined = java.util.Arrays.copyOf(tail, tail.length + read);
            System.arraycopy(window, 0, joined, tail.length, read);
            tail = joined.length <= PDF_TAIL ? joined : java.util.Arrays.copyOfRange(joined, joined.length - PDF_TAIL, joined.length);
        }
        if (latin.contains("/Encrypt") || new String(tail, StandardCharsets.ISO_8859_1).contains("/Encrypt")) {
            throw new IllegalArgumentException("PDF رمزگذاری‌شده پذیرفته نمی‌شود");
        }
        return AttachmentFormat.PDF;
    }

    private static AttachmentFormat inspectOffice(InputStream in, byte[] head, AttachmentFormat declared) throws IOException {
        if (head.length < 4 || head[0] != 'P' || head[1] != 'K') {
            throw new IllegalArgumentException("محتوای فایل با سند Office هم‌خوان نیست");
        }
        boolean word = false;
        boolean slides = false;
        boolean sheet = false;
        boolean macro = false;
        int entries = 0;
        long total = 0;
        byte[] buffer = new byte[64 * 1024];
        try (ZipInputStream zip = new ZipInputStream(in)) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (++entries > ZIP_ENTRY_LIMIT) {
                    throw new IllegalArgumentException("ساختار فایل فشرده بیش از حد تو در تو یا شلوغ است");
                }
                long entryBytes = Math.max(entry.getSize(), entry.getCompressedSize());
                if (entryBytes > 30_000_000L) {
                    throw new IllegalArgumentException("بخشی از فایل بیش از حد بزرگ است");
                }
                String name = entry.getName().replace('\\', '/').toLowerCase(Locale.ROOT);
                if (name.contains("vbaproject.bin") || name.endsWith(".docm") || name.endsWith(".xlsm") || name.endsWith(".pptm")) {
                    macro = true;
                }
                if ("[content_types].xml".equals(name)) {
                    String xml = new String(zip.readNBytes(64 * 1024), StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
                    word = xml.contains("/word/");
                    slides = xml.contains("/ppt/");
                    sheet = xml.contains("/xl/");
                }
                long unpacked = 0;
                for (int read; (read = zip.read(buffer)) > 0; ) {
                    unpacked += read;
                    if (unpacked > ZIP_ENTRY_BYTES || total + unpacked > ZIP_TOTAL_BYTES) {
                        throw new IllegalArgumentException("محتوای بازشدهٔ فایل بیش از حد بزرگ است");
                    }
                }
                total += unpacked;
                zip.closeEntry();
            }
        } catch (IllegalArgumentException ex) {
            throw ex;
        } catch (IOException ex) {
            throw new IllegalArgumentException("فایل فشرده قابل بررسی نیست");
        }
        if (macro) {
            throw new IllegalArgumentException("فایل دارای ماکرو پذیرفته نمی‌شود");
        }
        boolean matches = switch (declared) {
            case DOCX -> word && !slides && !sheet;
            case PPTX -> slides && !word && !sheet;
            case XLSX -> sheet && !word && !slides;
            default -> false;
        };
        if (!matches) {
            throw new IllegalArgumentException("نوع واقعی فایل با پسوند آن یکی نیست");
        }
        return declared;
    }

    private static AttachmentFormat inspectText(InputStream in, byte[] head, AttachmentFormat declared) throws IOException {
        if (startsWith(head, new byte[]{'P', 'K'}) || startsWith(head, new byte[]{'%', 'P', 'D', 'F'})) {
            throw new IllegalArgumentException("این فایل متن ساده نیست");
        }
        byte[] probe = in.readNBytes(TEXT_PROBE);
        for (byte value : probe) {
            if (value == 0) {
                throw new IllegalArgumentException("فقط متن UTF-8 پذیرفته می‌شود");
            }
        }
        return declared;
    }

    private static boolean startsWith(byte[] data, byte[] prefix) {
        if (data.length < prefix.length) {
            return false;
        }
        for (int i = 0; i < prefix.length; i++) {
            if (data[i] != prefix[i]) {
                return false;
            }
        }
        return true;
    }

    private static String extension(String filename) {
        if (filename == null) {
            return "";
        }
        String base = filename.replace('\\', '/');
        int slash = base.lastIndexOf('/');
        if (slash >= 0) {
            base = base.substring(slash + 1);
        }
        int dot = base.lastIndexOf('.');
        if (dot <= 0 || dot == base.length() - 1) {
            return "";
        }
        return base.substring(dot + 1);
    }
}
