package com.hnp.privatechatbot.util;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class SlidingWindowTest {

    @Test
    void limitsEachKeyAndForgetsOldRequests() {
        SlidingWindow window = new SlidingWindow(Duration.ofSeconds(10), 100);
        assertThat(window.allow("a", 2, 1_000)).isTrue();
        assertThat(window.allow("a", 2, 2_000)).isTrue();
        assertThat(window.allow("a", 2, 3_000)).isFalse();
        assertThat(window.allow("b", 2, 3_000)).isTrue();
        assertThat(window.allow("a", 2, 11_000)).isTrue();
        assertThat(window.allow("a", 2, 11_500)).isFalse();
        window.purge(13_500);
        assertThat(window.size()).isEqualTo(1);
        window.purge(60_000);
        assertThat(window.size()).isZero();
    }

    @Test
    void neverKeepsMoreKeysThanAllowed() {
        SlidingWindow window = new SlidingWindow(Duration.ofHours(1), 100);
        for (int i = 0; i < 10_000; i++) {
            window.allow("ip" + i, 1, i);
            // An address in use keeps its count.
            window.allow("busy", 1, i);
        }
        assertThat(window.size()).isEqualTo(100);
        assertThat(window.allow("busy", 1, 10_000)).isFalse();
    }
}
