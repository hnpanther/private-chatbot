package com.hnp.privatechatbot.service;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Some OpenAI-compatible gateways reject a prompt when the reserved completion
 * budget plus the input exceeds the model window. The file text itself can still fit.
 */
final class ContextWindow {

    private static final Pattern CONTEXT = Pattern.compile("maximum context length is (\\d+)");
    /**
     * Gateways stop counting once the reserved completion no longer fits, so the reported
     * input size is only the overflow point. A smaller fixed completion is the safe retry.
     */
    static final int RETRY_OUTPUT = 1500;

    private ContextWindow() {}

    /** Output budget that keeps this prompt inside the reported window, or null when it cannot. */
    record Fit(int contextTokens, int inputTokens, int maxOutputTokens) {}

    static Fit fit(Throwable error) {
        String text = messages(error);
        if (text.isEmpty()) {
            return null;
        }
        Matcher context = CONTEXT.matcher(text);
        if (!context.find()) {
            return null;
        }
        int window = Integer.parseInt(context.group(1));
        if (window <= RETRY_OUTPUT + 1000) {
            return null;
        }
        return new Fit(window, 0, RETRY_OUTPUT);
    }

    private static String messages(Throwable error) {
        StringBuilder out = new StringBuilder();
        Throwable current = error;
        int guard = 0;
        while (current != null && guard++ < 8) {
            if (current.getMessage() != null) {
                out.append(current.getMessage()).append('\n');
            }
            current = current.getCause();
        }
        return out.toString();
    }
}
