package com.hnp.privatechatbot.util;

/** Address and key rules shared by the global chat client, the per-chatbot clients and the embedding client. */
public final class LlmEndpoint {

    private LlmEndpoint() {
    }

    /**
     * @param header complete value of the {@code Authorization} header
     * @param key    key without its scheme, as the SDK expects it
     */
    public record Authorization(String header, String key) {}

    /** A stored key may carry its scheme ({@code apikey <key>} or {@code Bearer <key>}). A bare key uses Bearer. */
    public static Authorization authorization(String stored) {
        String value = stored == null ? "" : stored.strip();
        for (String scheme : new String[] {"apikey ", "Bearer "}) {
            if (value.regionMatches(true, 0, scheme, 0, scheme.length())) {
                return new Authorization(value, value.substring(scheme.length()).strip());
            }
        }
        return new Authorization("Bearer " + value, value);
    }

    /** The native Ollama API adds its own path, so a trailing slash, {@code /v1} or {@code /api} is removed. */
    public static String ollamaBaseUrl(String url) {
        return url.strip().replaceFirst("/+$", "").replaceFirst("(?i)/(?:v1|api)$", "").replaceFirst("/+$", "");
    }
}
