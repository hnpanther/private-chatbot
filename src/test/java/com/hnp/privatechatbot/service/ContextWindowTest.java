package com.hnp.privatechatbot.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ContextWindowTest {

    @Test
    void fit_leavesRoomForAnAnswerWhenTheFileFillsTheWindow() {
        var error = new RuntimeException("400: This model's maximum context length is 64000 tokens. "
                + "However, you requested 4096 output tokens and your prompt contains at least 59905 input tokens, "
                + "for a total of at least 64001 tokens.");

        var fit = ContextWindow.fit(error);

        assertThat(fit).isNotNull();
        assertThat(fit.contextTokens()).isEqualTo(64000);
        assertThat(fit.maxOutputTokens()).isEqualTo(ContextWindow.RETRY_OUTPUT);
    }

    @Test
    void fit_ignoresUnrelatedProviderErrors() {
        assertThat(ContextWindow.fit(new RuntimeException("connection reset"))).isNull();
    }
}
