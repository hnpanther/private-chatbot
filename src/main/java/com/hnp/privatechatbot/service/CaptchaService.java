package com.hnp.privatechatbot.service;

import jakarta.servlet.http.HttpSession;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.geom.AffineTransform;
import java.awt.geom.Path2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;

/**
 * 100% offline, self-contained numeric CAPTCHA generator and verifier for air-gapped environments.
 *
 * <p>Generates a 5-digit numeric challenge stored in the caller's {@link HttpSession} with a
 * 5-minute TTL and single-use consumption (preventing replay and online guessing). Renders each
 * digit directly as smooth geometric vector strokes onto a {@link BufferedImage} PNG without
 * invoking any OS/AWT font loader, ensuring reliable operation across minimal headless Linux
 * Docker images as well as Windows hosts.
 */
@Service
@Slf4j
public class CaptchaService {

    /** Session attribute holding the expected 5-digit ASCII code. */
    public static final String SESSION_ATTR_CODE = "PCB_CAPTCHA_CODE";
    /** Session attribute holding the expiration epoch millisecond timestamp. */
    public static final String SESSION_ATTR_EXPIRES_AT = "PCB_CAPTCHA_EXPIRES_AT";

    private static final int CODE_LENGTH = 5;
    private static final int WIDTH = 168;
    private static final int HEIGHT = 52;
    private static final long TTL_MILLIS = Duration.ofMinutes(5).toMillis();

    /** High-contrast dark ink colors used for individual digits on the light canvas. */
    private static final Color[] DIGIT_COLORS = {
            new Color(15, 41, 66),
            new Color(18, 63, 55),
            new Color(49, 46, 129),
            new Color(109, 40, 217),
            new Color(124, 45, 18),
            new Color(30, 58, 95)
    };

    private final SecureRandom random = new SecureRandom();

    @Value("${app.captcha.enabled:true}")
    private boolean enabled = true;

    public boolean isEnabled() {
        return enabled;
    }

    /** Generates a new 5-digit challenge, stores it in {@code session}, and returns PNG bytes. */
    public byte[] generatePng(HttpSession session) {
        String code = generateNumericCode();
        if (session != null) {
            session.setAttribute(SESSION_ATTR_CODE, code);
            session.setAttribute(SESSION_ATTR_EXPIRES_AT, System.currentTimeMillis() + TTL_MILLIS);
        }
        return renderPng(code);
    }

    /**
     * Verifies {@code submitted} against the code stored in {@code session} and immediately consumes
     * (removes) the stored challenge regardless of outcome so codes can never be replayed.
     *
     * <p>Accepts ASCII, Persian ({@code U+06F0..U+06F9}), and Arabic-Indic ({@code U+0660..U+0669}) digits.
     */
    public boolean verifyAndConsume(HttpSession session, String submitted) {
        if (!enabled) {
            return true;
        }
        if (session == null) {
            return false;
        }
        Object expectedObj = session.getAttribute(SESSION_ATTR_CODE);
        Object expiresObj = session.getAttribute(SESSION_ATTR_EXPIRES_AT);
        // Always consume immediately to prevent replay or brute-force attempts on one challenge.
        session.removeAttribute(SESSION_ATTR_CODE);
        session.removeAttribute(SESSION_ATTR_EXPIRES_AT);

        if (!(expectedObj instanceof String expected) || expected.isEmpty()) {
            return false;
        }
        long expiresAt = (expiresObj instanceof Long ts) ? ts : 0L;
        if (System.currentTimeMillis() > expiresAt) {
            return false;
        }
        String normalized = normalizeDigits(submitted);
        if (normalized.length() != expected.length()) {
            return false;
        }
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.US_ASCII),
                normalized.getBytes(StandardCharsets.US_ASCII));
    }

    /** Normalizes Persian and Arabic-Indic digits to ASCII {@code '0'..'9'} and trims spaces. */
    public static String normalizeDigits(String raw) {
        if (raw == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (Character.isWhitespace(c)) {
                continue;
            }
            if (c >= '\u06F0' && c <= '\u06F9') {
                out.append((char) ('0' + (c - '\u06F0')));
            } else if (c >= '\u0660' && c <= '\u0669') {
                out.append((char) ('0' + (c - '\u0660')));
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    private String generateNumericCode() {
        StringBuilder sb = new StringBuilder(CODE_LENGTH);
        for (int i = 0; i < CODE_LENGTH; i++) {
            sb.append(random.nextInt(10));
        }
        return sb.toString();
    }

    /**
     * Renders a crisp raster PNG with pure geometric vector strokes (zero OS font dependencies).
     */
    byte[] renderPng(String code) {
        BufferedImage image = new BufferedImage(WIDTH, HEIGHT, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);

            // Soft neutral background with subtle gradient
            GradientPaint bg = new GradientPaint(
                    0, 0, new Color(243, 247, 249),
                    WIDTH, HEIGHT, new Color(231, 240, 243));
            g.setPaint(bg);
            g.fillRect(0, 0, WIDTH, HEIGHT);

            // Light background speckles for mild OCR resistance without hurting human readability
            for (int i = 0; i < 42; i++) {
                g.setColor(new Color(
                        170 + random.nextInt(55),
                        185 + random.nextInt(50),
                        195 + random.nextInt(45)));
                int x = random.nextInt(WIDTH);
                int y = random.nextInt(HEIGHT);
                g.fillOval(x, y, 2, 2);
            }

            // Subtle background wave lines behind digits
            g.setStroke(new BasicStroke(1.2f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            for (int i = 0; i < 3; i++) {
                g.setColor(new Color(
                        155 + random.nextInt(50),
                        175 + random.nextInt(45),
                        188 + random.nextInt(40)));
                Path2D wave = new Path2D.Double();
                double y0 = 10 + random.nextInt(HEIGHT - 20);
                double y1 = 8 + random.nextInt(HEIGHT - 16);
                double y2 = 8 + random.nextInt(HEIGHT - 16);
                double y3 = 10 + random.nextInt(HEIGHT - 20);
                wave.moveTo(4, y0);
                wave.curveTo(WIDTH * 0.33, y1, WIDTH * 0.66, y2, WIDTH - 4, y3);
                g.draw(wave);
            }

            // Draw each digit using normalized [0..1] x [0..1] geometric strokes scaled into its slot
            double slotWidth = (WIDTH - 24.0) / code.length();
            double glyphW = 16.5;
            double glyphH = 26.0;

            for (int i = 0; i < code.length(); i++) {
                int digit = code.charAt(i) - '0';
                double centerX = 12.0 + slotWidth * i + slotWidth * 0.5 + (random.nextDouble() * 3.0 - 1.5);
                double centerY = HEIGHT * 0.5 + (random.nextDouble() * 6.0 - 3.0);
                double angleRad = Math.toRadians(random.nextDouble() * 22.0 - 11.0);
                double scale = 0.94 + random.nextDouble() * 0.12;

                AffineTransform saved = g.getTransform();
                g.translate(centerX, centerY);
                g.rotate(angleRad);
                g.scale(scale, scale);

                Path2D glyph = buildDigitPath(digit, glyphW, glyphH);
                g.setColor(DIGIT_COLORS[random.nextInt(DIGIT_COLORS.length)]);
                g.setStroke(new BasicStroke(3.4f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                g.draw(glyph);
                g.setTransform(saved);
            }

            // One faint foreground arc to disrupt naive connected-component segmentation
            g.setColor(new Color(140, 165, 178, 125));
            g.setStroke(new BasicStroke(1.3f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            Path2D fg = new Path2D.Double();
            fg.moveTo(8, 12 + random.nextInt(HEIGHT - 24));
            fg.quadTo(WIDTH * 0.5, 6 + random.nextInt(HEIGHT - 12), WIDTH - 8, 12 + random.nextInt(HEIGHT - 24));
            g.draw(fg);
        } finally {
            g.dispose();
        }

        try (ByteArrayOutputStream out = new ByteArrayOutputStream(2048)) {
            ImageIO.write(image, "png", out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("Failed to encode CAPTCHA PNG image", e);
        }
    }

    /**
     * Constructs a clean, human-readable rounded vector path centered at {@code (0, 0)}
     * for digits {@code 0..9}, requiring zero external or system fonts.
     */
    private static Path2D buildDigitPath(int digit, double w, double h) {
        double l = -w / 2.0;
        double r = w / 2.0;
        double t = -h / 2.0;
        double b = h / 2.0;
        double m = 0.0;
        Path2D p = new Path2D.Double();

        switch (digit) {
            case 0 -> {
                p.moveTo(0, t);
                p.curveTo(r * 1.15, t, r * 1.15, b, 0, b);
                p.curveTo(l * 1.15, b, l * 1.15, t, 0, t);
            }
            case 1 -> {
                p.moveTo(l * 0.45, t + h * 0.22);
                p.lineTo(0.05 * w, t);
                p.lineTo(0.05 * w, b);
                p.moveTo(l * 0.65, b);
                p.lineTo(r * 0.70, b);
            }
            case 2 -> {
                p.moveTo(l * 0.90, t + h * 0.24);
                p.curveTo(l * 0.80, t - h * 0.08, r * 1.05, t - h * 0.06, r * 0.92, t + h * 0.26);
                p.curveTo(r * 0.80, m + h * 0.05, l * 0.55, b - h * 0.15, l * 0.92, b);
                p.lineTo(r * 0.95, b);
            }
            case 3 -> {
                p.moveTo(l * 0.85, t + h * 0.16);
                p.curveTo(l * 0.30, t - h * 0.08, r * 1.10, t - h * 0.04, r * 0.88, t + h * 0.26);
                p.curveTo(r * 0.78, m - h * 0.02, l * 0.10, m, l * 0.10, m);
                p.curveTo(r * 1.15, m, r * 1.15, b + h * 0.05, l * 0.10, b);
                p.quadTo(l * 0.70, b - h * 0.02, l * 0.90, b - h * 0.14);
            }
            case 4 -> {
                p.moveTo(r * 0.42, b);
                p.lineTo(r * 0.42, t);
                p.lineTo(l * 0.95, m + h * 0.16);
                p.lineTo(r * 0.95, m + h * 0.16);
            }
            case 5 -> {
                p.moveTo(r * 0.85, t);
                p.lineTo(l * 0.75, t);
                p.lineTo(l * 0.85, m - h * 0.04);
                p.curveTo(r * 1.15, m - h * 0.16, r * 1.15, b + h * 0.08, l * 0.10, b);
                p.quadTo(l * 0.65, b - h * 0.02, l * 0.90, b - h * 0.14);
            }
            case 6 -> {
                p.moveTo(r * 0.75, t + h * 0.10);
                p.curveTo(l * 0.90, t - h * 0.12, l * 1.10, b + h * 0.06, 0, b);
                p.curveTo(r * 1.15, b, r * 1.05, m - h * 0.06, 0, m - h * 0.02);
                p.quadTo(l * 0.85, m + h * 0.02, l * 0.85, m + h * 0.20);
            }
            case 7 -> {
                p.moveTo(l * 0.92, t);
                p.lineTo(r * 0.92, t);
                p.quadTo(r * 0.20, m, l * 0.25, b);
            }
            case 8 -> {
                p.moveTo(0, m - h * 0.02);
                p.curveTo(r * 1.05, m - h * 0.02, r * 0.95, t, 0, t);
                p.curveTo(l * 0.95, t, l * 1.05, m - h * 0.02, 0, m - h * 0.02);
                p.curveTo(r * 1.18, m, r * 1.12, b, 0, b);
                p.curveTo(l * 1.12, b, l * 1.18, m, 0, m - h * 0.02);
            }
            case 9 -> {
                p.moveTo(l * 0.75, b - h * 0.10);
                p.curveTo(r * 0.90, b + h * 0.12, r * 1.10, t - h * 0.06, 0, t);
                p.curveTo(l * 1.15, t, l * 1.05, m + h * 0.06, 0, m + h * 0.02);
                p.quadTo(r * 0.85, m - h * 0.02, r * 0.85, m - h * 0.20);
            }
            default -> {
                p.moveTo(l, t);
                p.lineTo(r, b);
            }
        }
        return p;
    }
}
