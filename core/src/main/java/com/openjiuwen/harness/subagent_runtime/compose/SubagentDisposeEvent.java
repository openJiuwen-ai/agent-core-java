/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime.compose;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Event asking subscribers which preset subagents they want removed from the roster.
 *
 * <p>Mirrors {@code SubagentDisposeInput} / {@code SubagentDisposeOutput} in
 * {@code openjiuwen/core/events/builtins/event_types/subagent_events.py}.</p>
 *
 * <p>Subscribers may only remove presets: a name outside {@link #presetNames} is ignored here with
 * a warning, because a package must not be able to remove another package's subagent.</p>
 *
 * @since 0.1.19
 */
public final class SubagentDisposeEvent {

    private static final Logger LOGGER = LoggerFactory.getLogger(SubagentDisposeEvent.class);

    /** Resolved language the host hands to subscribers. */
    public final String language;

    /** Names that may be removed: the host's own preset roster. */
    public final List<String> presetNames;

    private final Set<String> removed = new LinkedHashSet<>();

    /**
     * Creates the dispose event.
     *
     * @param language resolved language, may be {@code null}
     * @param presetNames removable preset names, may be {@code null}
     */
    public SubagentDisposeEvent(String language, Collection<String> presetNames) {
        this.language = language == null ? "" : language;
        this.presetNames = presetNames == null
                ? List.of() : List.copyOf(new LinkedHashSet<>(presetNames));
    }

    /**
     * Requests removal of one preset subagent.
     *
     * @param name preset name; ignored when blank or not a preset
     */
    public void remove(String name) {
        if (name == null || name.isBlank()) {
            return;
        }
        if (!presetNames.contains(name)) {
            LOGGER.warn("[SubagentDisposeEvent] ignoring removal of non-preset sub-agent: {}", name);
            return;
        }
        synchronized (removed) {
            removed.add(name);
        }
    }

    /**
     * Returns the requested removals in call order.
     *
     * @return snapshot of the removed names, never {@code null}
     */
    public Set<String> removedNames() {
        synchronized (removed) {
            return new LinkedHashSet<>(removed);
        }
    }
}
