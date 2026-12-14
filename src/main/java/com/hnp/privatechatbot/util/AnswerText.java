package com.hnp.privatechatbot.util;

import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Locale;

/** Remove provider reasoning before rendering, persisting or resending assistant text. */
public final class AnswerText {
    private static final List<String> TAGS = List.of("<think>", "</think>", "<thought>", "</thought>");
    private final StringBuilder pending = new StringBuilder();
    private int depth;
    private boolean code;

    private AnswerText() {}

    /** Use a separate parser for each subscription, including retries. */
    public static Flux<String> visible(Flux<String> source) {
        return Flux.defer(() -> {
            AnswerText parser = new AnswerText();
            return source.map(parser::feed).filter(s -> !s.isEmpty())
                    .concatWith(Flux.defer(() -> Flux.just(parser.finish()).filter(s -> !s.isEmpty())));
        });
    }

    /** Apply the same rules to completed responses and historical messages. */
    public static String clean(String text) {
        if (text == null) return "";
        if (!text.contains("<")) return text;
        AnswerText parser = new AnswerText();
        String result = parser.feed(text) + parser.finish();
        // Repeated unclosed tags or an orphan closing tag followed by another truncated
        // block indicate malformed reasoning. Do not retain its preamble as a final answer.
        if (parser.depth > 1 || (parser.depth > 0 && text.stripLeading().matches("(?is)^</(?:think|thought)>.*"))) {
            return "";
        }
        return result;
    }

    /** Hold only possible tag prefixes. An incomplete reasoning block stays private. */
    private String feed(String delta) {
        StringBuilder visible = new StringBuilder();
        for (int i = 0; i < delta.length(); i++) {
            char c = delta.charAt(i);
            if (pending.isEmpty() && (c != '<' || code)) {
                if (depth == 0) {
                    if (c == '`') code = !code;
                    visible.append(c);
                }
                continue;
            }
            pending.append(c);
            while (!pending.isEmpty()) {
                String candidate = pending.toString().toLowerCase(Locale.ROOT);
                if (TAGS.contains(candidate)) {
                    depth = candidate.startsWith("</") ? Math.max(0, depth - 1) : depth + 1;
                    pending.setLength(0);
                } else if (TAGS.stream().anyMatch(tag -> tag.startsWith(candidate))) {
                    break;
                } else {
                    if (depth == 0) visible.append(pending.charAt(0));
                    pending.deleteCharAt(0);
                }
            }
        }
        return visible.toString();
    }

    /** A trailing literal less-than sign is valid Markdown outside a reasoning block. */
    private String finish() {
        return depth == 0 ? pending.toString() : "";
    }
}
