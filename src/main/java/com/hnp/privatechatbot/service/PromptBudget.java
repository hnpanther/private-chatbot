package com.hnp.privatechatbot.service;

/**
 * Decides whether attachment text still fits one model turn.
 * The check is shared by the synchronous and streaming paths.
 * Text that does not fit is not cut. Phase 6 retrieves it from the private corpus instead.
 */
public final class PromptBudget {

    private PromptBudget() {
    }

    /**
     * Characters left for attachment evidence.
     * The window keeps the same reserve already used for system text, output and a safety margin.
     * {@code directCap} is the configured ceiling for file text. The smaller of the two wins.
     */
    public static int room(int contextTokens, int occupiedChars, int directCap) {
        int window = window(contextTokens);
        int free = Math.max(0, window - Math.max(0, occupiedChars));
        int cap = directCap < 0 ? free : Math.max(0, directCap);
        return Math.min(free, cap);
    }

    /** Prompt characters that fit a model window after reserving the answer and a safety margin. */
    public static int window(int contextTokens) {
        return Math.max(8_000, (Math.max(8_000, contextTokens) - 4_500) * 2);
    }

    /** Refuses the turn when the evidence cannot be sent intact. */
    public static void require(String evidence, int room) {
        if (evidence == null || evidence.isBlank() || evidence.length() <= room) {
            return;
        }
        throw new AttachmentTooLargeException(evidence.length(), room);
    }
}
