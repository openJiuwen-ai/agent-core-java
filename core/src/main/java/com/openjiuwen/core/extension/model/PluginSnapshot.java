/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.extension.model;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;

/**
 * Point-in-time view of every plugin the platform knows about.
 *
 * <p>Intended for diagnostics endpoints and post-mortem inspection: it captures the state map, the
 * event bus generation and the moment of capture, which together are enough to reconstruct what the
 * running system looked like.</p>
 *
 * @param states       plugin id to current state
 * @param generation   event bus generation at capture time
 * @param capturedAt   when the snapshot was taken
 */
public record PluginSnapshot(
        Map<String, PluginState> states,
        long generation,
        Instant capturedAt) {

    public PluginSnapshot {
        states = states == null ? Map.of() : Map.copyOf(states);
        capturedAt = capturedAt == null ? Instant.now() : capturedAt;
    }

    /**
     * Number of plugins currently serving dispatch.
     *
     * @return count of plugins in {@link PluginState#ENABLED}
     */
    public int enabledCount() {
        return countOf(PluginState.ENABLED);
    }

    /**
     * Number of plugins known to the platform.
     *
     * @return total plugin count
     */
    public int totalCount() {
        return states.size();
    }

    /**
     * Number of plugins in a given state.
     *
     * @param state the state to count
     * @return the count
     */
    public int countOf(PluginState state) {
        Objects.requireNonNull(state, "state");
        int total = 0;
        for (PluginState current : states.values()) {
            if (current == state) {
                total++;
            }
        }
        return total;
    }

    /**
     * Whether any plugin is stuck in a state that needs operator attention.
     *
     * @return {@code true} when at least one plugin is {@code ERROR} or {@code STALE}
     */
    public boolean needsAttention() {
        return countOf(PluginState.ERROR) > 0 || countOf(PluginState.STALE) > 0;
    }
}
