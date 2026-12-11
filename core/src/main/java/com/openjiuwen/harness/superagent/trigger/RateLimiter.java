/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.trigger;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Sliding-window rate limiter keyed by an arbitrary scope string.
 *
 * <p>Used by the fast path to bound a single source and a single thread.</p>
 *
 * @since 0.1.17
 */
public final class RateLimiter {
    private static final Duration WINDOW = Duration.ofMinutes(1);

    private final Clock clock;
    private final Map<String, Deque<Instant>> events = new ConcurrentHashMap<>();

    public RateLimiter() {
        this(Clock.systemUTC());
    }

    public RateLimiter(Clock clock) {
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    /**
     * Check and consume one slot.
     *
     * @param key scope key, e.g. {@code source:im.feishu} or {@code thread:pr:42}
     * @param limitPerMinute maximum accepted events per minute; non-positive disables the limit
     * @return {@code true} when the event is allowed
     */
    public boolean allow(String key, int limitPerMinute) {
        if (limitPerMinute <= 0 || key == null || key.isBlank()) {
            return true;
        }
        Instant now = clock.instant();
        Deque<Instant> window = events.computeIfAbsent(key, ignored -> new ArrayDeque<>());
        synchronized (window) {
            Instant cutoff = now.minus(WINDOW);
            while (!window.isEmpty() && window.peekFirst().isBefore(cutoff)) {
                window.pollFirst();
            }
            if (window.size() >= limitPerMinute) {
                return false;
            }
            window.addLast(now);
            return true;
        }
    }

    /**
     * Current number of tracked scopes; intended for diagnostics and tests.
     *
     * @return the number of scopes currently tracked by this limiter
     */
    public int scopeCount() {
        return events.size();
    }
}
