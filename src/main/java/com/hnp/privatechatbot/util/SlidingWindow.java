package com.hnp.privatechatbot.util;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Counts requests per key, such as an IP address, within a moving period. The number of keys is limited, and the
 * least recently used key is dropped first, so many different addresses cannot fill the memory.
 */
public final class SlidingWindow {

    private final long periodMs;
    private final Map<String, ArrayDeque<Long>> requests;

    public SlidingWindow(Duration period, int maxKeys) {
        this.periodMs = period.toMillis();
        this.requests = new LinkedHashMap<>(16, .75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, ArrayDeque<Long>> eldest) {
                return size() > maxKeys;
            }
        };
    }

    /** Records one request, or returns false without recording when {@code limit} is reached. */
    public boolean allow(String key, int limit) {
        return allow(key, limit, System.currentTimeMillis());
    }

    synchronized boolean allow(String key, int limit, long now) {
        ArrayDeque<Long> times = requests.computeIfAbsent(key, k -> new ArrayDeque<>());
        expire(times, now);
        if (times.size() >= limit) {
            return false;
        }
        times.addLast(now);
        return true;
    }

    /** Removes keys without a request in the current period. */
    public void purge() {
        purge(System.currentTimeMillis());
    }

    synchronized void purge(long now) {
        requests.values().removeIf(times -> {
            expire(times, now);
            return times.isEmpty();
        });
    }

    public synchronized int size() {
        return requests.size();
    }

    public synchronized void clear() {
        requests.clear();
    }

    private void expire(ArrayDeque<Long> times, long now) {
        while (!times.isEmpty() && times.peekFirst() <= now - periodMs) {
            times.pollFirst();
        }
    }
}
