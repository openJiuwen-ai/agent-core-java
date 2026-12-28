/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.extension.lifecycle;

import com.openjiuwen.core.extension.model.PluginState;

import java.time.Instant;
import java.util.Objects;

/**
 * Notification that a plugin moved between lifecycle states.
 *
 * <p>Listeners are observers only. They are invoked after the transition has already taken effect and
 * inside the manager's lock, so an implementation must be fast and must never call back into
 * {@code PluginManager} or it will deadlock the transition that produced the event.</p>
 *
 * @param pluginId  the plugin that changed
 * @param from      previous state, {@code null} for the first observed transition
 * @param to        new state
 * @param at        when the transition completed
 * @param detail    human readable context, empty when there is nothing to add
 * @param failure   the error that caused an {@code ERROR} transition, otherwise {@code null}
 */
public record PluginLifecycleEvent(
        String pluginId,
        PluginState from,
        PluginState to,
        Instant at,
        String detail,
        Throwable failure) {

    public PluginLifecycleEvent {
        Objects.requireNonNull(pluginId, "pluginId");
        Objects.requireNonNull(to, "to");
        at = at == null ? Instant.now() : at;
        detail = detail == null ? "" : detail;
    }

    /**
     * Creates an event without failure context.
     *
     * @param pluginId the plugin that changed
     * @param from     previous state
     * @param to       new state
     * @param detail   context
     * @return the event
     */
    public static PluginLifecycleEvent of(String pluginId, PluginState from, PluginState to, String detail) {
        return new PluginLifecycleEvent(pluginId, from, to, Instant.now(), detail, null);
    }

    /**
     * Whether this transition represents a failure.
     *
     * @return {@code true} when the plugin entered {@code ERROR}
     */
    public boolean isFailure() {
        return to == PluginState.ERROR || failure != null;
    }
}
