/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime.compose;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * Event asking subscribers which extra subagents they contribute to the roster.
 *
 * <p>Mirrors {@code SubagentRegisterInput} / {@code SubagentRegisterOutput} in
 * {@code openjiuwen/core/events/builtins/event_types/subagent_events.py}.</p>
 *
 * <p>Python's {@code bus.trigger(event)} returns the handler output; the Java {@code EventBus}
 * publishes with a {@code void} method, so the event object carries both the read-only input
 * ({@link #language}, {@link #occupiedNames}) and the collected contributions. Subscribers call
 * {@link #addSpec(Object)}; the composer reads them back with {@link #specs()}. Duplicate names are
 * filtered by the composer, not by the event.</p>
 *
 * @since 0.1.19
 */
public final class SubagentRegisterEvent {

    /** Resolved language the host hands to subscribers. */
    public final String language;

    /** Names already taken; a subscription must not reuse one of these. */
    public final List<String> occupiedNames;

    private final List<Object> contributed = new ArrayList<>();

    /**
     * Creates the register event.
     *
     * @param language resolved language, may be {@code null}
     * @param occupiedNames names that are already occupied, may be {@code null}
     */
    public SubagentRegisterEvent(String language, Collection<String> occupiedNames) {
        this.language = language == null ? "" : language;
        this.occupiedNames = occupiedNames == null
                ? List.of() : List.copyOf(new LinkedHashSet<>(occupiedNames));
    }

    /**
     * Declares one contributed spec.
     *
     * <p>Safe to call from several subscriber threads: contributions are collected in call order.</p>
     *
     * @param spec subagent declaration, ignored when {@code null}
     */
    public void addSpec(Object spec) {
        if (spec == null) {
            return;
        }
        synchronized (contributed) {
            contributed.add(spec);
        }
    }

    /**
     * Returns the contributed specs in declare order.
     *
     * @return snapshot of the contributions, never {@code null}
     */
    public List<Object> specs() {
        synchronized (contributed) {
            return new ArrayList<>(contributed);
        }
    }
}
