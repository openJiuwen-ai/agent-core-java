/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.extension.model;

import java.util.EnumSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Legal transitions of the plugin state machine.
 *
 * <p>Encoding the table in one place keeps every caller honest: an operation that would move a plugin
 * along an illegal edge fails fast with a clear message instead of leaving the registry in a state no
 * other component expects.</p>
 *
 * @since 2026-12-17
 */
public final class PluginStateMachine {
    /** Edges the machine permits, keyed by source state. */
    private static final Map<PluginState, Set<PluginState>> ALLOWED = Map.of(
            PluginState.UNINSTALLED, EnumSet.of(PluginState.INSTALLED),
            PluginState.INSTALLED, EnumSet.of(
                    PluginState.LOADING,
                    PluginState.UNINSTALLING,
                    PluginState.ERROR),
            PluginState.LOADING, EnumSet.of(
                    PluginState.ENABLED,
                    PluginState.ERROR),
            PluginState.ENABLED, EnumSet.of(
                    PluginState.DISABLING,
                    PluginState.UNINSTALLING,
                    PluginState.ERROR),
            PluginState.DISABLING, EnumSet.of(
                    PluginState.DISABLED,
                    PluginState.STALE,
                    PluginState.ERROR),
            PluginState.DISABLED, EnumSet.of(
                    PluginState.LOADING,
                    PluginState.UNINSTALLING,
                    PluginState.ERROR),
            PluginState.UNINSTALLING, EnumSet.of(
                    PluginState.UNINSTALLED,
                    PluginState.STALE,
                    PluginState.ERROR),
            // Recovery paths: an error is recoverable by disable, and the enable path may be retried.
            PluginState.ERROR, EnumSet.of(
                    PluginState.DISABLED,
                    PluginState.LOADING,
                    PluginState.UNINSTALLING,
                    PluginState.UNINSTALLED),
            // A stale plugin keeps its files pinned by a leaked loader; it may still be cleaned up or
            // replaced by a hot update that reloads it through the normal LOADING path.
            PluginState.STALE, EnumSet.of(
                    PluginState.DISABLED,
                    PluginState.LOADING,
                    PluginState.UNINSTALLING,
                    PluginState.UNINSTALLED,
                    PluginState.ERROR));

    private PluginStateMachine() {
    }

    /**
     * Whether a transition is legal.
     *
     * @param from source state
     * @param to   target state
     * @return {@code true} when the machine has an edge from {@code from} to {@code to}
     */
    public static boolean isAllowed(PluginState from, PluginState to) {
        Objects.requireNonNull(from, "from");
        Objects.requireNonNull(to, "to");
        Set<PluginState> targets = ALLOWED.get(from);
        return targets != null && targets.contains(to);
    }

    /**
     * Fails when a transition is illegal.
     *
     * @param pluginId the plugin being transitioned
     * @param from     source state
     * @param to       target state
     * @throws IllegalStateException when the machine forbids the edge
     */
    public static void requireAllowed(String pluginId, PluginState from, PluginState to) {
        if (!isAllowed(from, to)) {
            throw new IllegalStateException(
                    "plugin " + pluginId + " cannot move from " + from + " to " + to
                            + "; allowed targets: " + ALLOWED.getOrDefault(from, Set.of()));
        }
    }
}
