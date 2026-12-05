/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.trigger;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Idempotency keys with a time-to-live and a hard size bound.
 *
 * <p>Used as the first fast-path check so a redelivered event never creates a
 * second worker.</p>
 *
 * @since 0.1.17
 */
public final class DedupStore {
    private final Duration ttl;
    private final int maxEntries;
    private final Clock clock;
    private final Map<String, Instant> seen = new ConcurrentHashMap<>();

    public DedupStore(Duration ttl, int maxEntries) {
        this(ttl, maxEntries, Clock.systemUTC());
    }

    public DedupStore(Duration ttl, int maxEntries, Clock clock) {
        if (ttl == null || ttl.isNegative() || ttl.isZero()) {
            throw new IllegalArgumentException("ttl must be positive");
        }
        if (maxEntries <= 0) {
            throw new IllegalArgumentException("maxEntries must be positive");
        }
        this.ttl = ttl;
        this.maxEntries = maxEntries;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    /**
     * Mark a key as seen.
     *
     * @param key idempotency key
     * @return {@code true} when the key is new, {@code false} when it was already seen
     */
    public boolean markIfNew(String key) {
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("dedup key must not be blank");
        }
        Instant now = clock.instant();
        purgeIfNeeded(now);
        boolean[] firstSeen = {false};
        seen.compute(key, (ignored, previous) -> {
            if (previous != null && !previous.plus(ttl).isBefore(now)) {
                return previous;
            }
            firstSeen[0] = true;
            return now;
        });
        return firstSeen[0];
    }

    /**
     * Current number of tracked keys.
     *
     * @return number of keys currently stored
     */
    public int size() {
        return seen.size();
    }

    private void purgeIfNeeded(Instant now) {
        if (seen.size() < maxEntries) {
            return;
        }
        seen.entrySet().removeIf(entry -> entry.getValue().plus(ttl).isBefore(now));
        if (seen.size() >= maxEntries) {
            // Bound reached with live entries: drop the oldest to keep the store bounded.
            seen.entrySet().stream()
                    .min(Map.Entry.comparingByValue())
                    .map(Map.Entry::getKey)
                    .ifPresent(seen::remove);
        }
    }
}
